package com.zxhhyj.level.samples

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SampleRulesVerificationTest {

    @Test
    fun `noSwallowCancellation rejects catch Exception without rethrow in suspend function`() {
        val source = """
            package testdata
            import kotlinx.coroutines.delay

            suspend fun badFetch(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (_: Exception) {
                    null
                }
            }
        """.trimIndent()

        val outcome = compileWithRules(source, CoroutineRules.noSwallowCancellation.id)
        assertEquals(ExitCode.COMPILATION_ERROR, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.errors().any { it.contains("may swallow CancellationException") }, outcome.formatted())
    }

    @Test
    fun `noSwallowCancellation rejects checking is CancellationException without throwing`() {
        val source = """
            package testdata
            import kotlinx.coroutines.CancellationException
            import kotlinx.coroutines.delay

            suspend fun badBranch(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        println(e.message) // BUG: checked type but forgot to throw!
                    }
                    null
                }
            }
        """.trimIndent()

        val outcome = compileWithRules(source, CoroutineRules.noSwallowCancellation.id)
        assertEquals(ExitCode.COMPILATION_ERROR, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.errors().any { it.contains("may swallow CancellationException") }, outcome.formatted())
    }

    @Test
    fun `noSwallowCancellation catches swallowing inside suspend lambda`() {
        val source = """
            package testdata
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.launch

            fun launchBad(scope: CoroutineScope) {
                scope.launch {
                    try {
                        delay(10)
                    } catch (_: Throwable) {
                        // swallowed inside suspend lambda!
                    }
                }
            }
        """.trimIndent()

        val outcome = compileWithRules(source, CoroutineRules.noSwallowCancellation.id)
        assertEquals(ExitCode.COMPILATION_ERROR, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.errors().any { it.contains("may swallow CancellationException") }, outcome.formatted())
    }

    @Test
    fun `noSwallowCancellation rejects runCatching with suspend call`() {
        val source = """
            package testdata
            import kotlinx.coroutines.delay

            suspend fun badRunCatching(): Result<String> = runCatching {
                delay(10)
                "ok"
            }
        """.trimIndent()

        val outcome = compileWithRules(source, CoroutineRules.noSwallowCancellation.id)
        assertEquals(ExitCode.COMPILATION_ERROR, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.errors().any { it.contains("runCatching swallows CancellationException") }, outcome.formatted())
    }

    @Test
    fun `noSwallowCancellation allows proper rethrow, when-branch rethrow, ensureActive, and Suppress`() {
        val source = """
            package testdata
            import kotlinx.coroutines.CancellationException
            import kotlinx.coroutines.currentCoroutineContext
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.ensureActive

            suspend fun goodDedicatedCatch(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }

            suspend fun goodIfRethrow(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
            }

            suspend fun goodWhenRethrow(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (e: Exception) {
                    when (e) {
                        is CancellationException -> throw e
                        else -> null
                    }
                }
            }

            suspend fun goodEnsureActive(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
            }

            suspend fun goodNonSuspendTry(): Int {
                return try {
                    "123".toInt()
                } catch (_: Exception) {
                    0
                }
            }

            @Suppress("level:noSwallowCancellation")
            suspend fun suppressedCatch(): String? {
                return try {
                    delay(10)
                    "ok"
                } catch (_: Exception) {
                    null
                }
            }
        """.trimIndent()

        val outcome = compileWithRules(source, CoroutineRules.noSwallowCancellation.id)
        assertEquals(ExitCode.OK, outcome.exitCode, outcome.formatted())
    }

    @Test
    fun `SafetyRules verifies require-check contracts and catches division by zero`() {
        val valid = """
            package testdata

            fun safeWithdraw(balance: Int, amount: Int): Int {
                require(balance >= amount && amount > 0)
                val remain = balance - amount
                check(remain >= 0 && remain < balance)
                return remain
            }

            fun safeSplit(total: Int, parts: Int): Int {
                require(total >= 0 && parts > 0)
                return total / parts
            }
        """.trimIndent()

        val ok = compileWithRules(valid, SafetyRules.requireAndCheck.id, SafetyRules.noDivByZero.id)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())

        val invalidDiv = """
            package testdata

            fun badSplit(total: Int, parts: Int): Int {
                require(total >= 0)
                return total / parts
            }
        """.trimIndent()

        val bad = compileWithRules(invalidDiv, SafetyRules.noDivByZero.id)
        assertEquals(ExitCode.COMPILATION_ERROR, bad.exitCode, bad.formatted())
        assertTrue(bad.errors().any { it.contains("[DivByZero]") && it.contains("parts = 0") }, bad.formatted())
    }

    @Test
    fun `BusinessFlowRules enforces EntitlementGateway before TicketIssuer using zero-string pathFlag`() {
        val good = """
            package testdata
            import com.zxhhyj.level.samples.EntitlementGateway
            import com.zxhhyj.level.samples.TicketIssuer

            fun issueSafely(userId: Long, fastFail: Boolean): String? {
                if (fastFail) return null
                if (!EntitlementGateway.verifyAccess(userId)) {
                    return null
                }
                return TicketIssuer.issueTicket(userId)
            }
        """.trimIndent()

        val ok = compileWithRules(good, BusinessFlowRules.ticketNeedsEntitlement.id)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())

        val badOneBranch = """
            package testdata
            import com.zxhhyj.level.samples.EntitlementGateway
            import com.zxhhyj.level.samples.TicketIssuer

            fun issueUnsafely(userId: Long, skipCheck: Boolean): String {
                if (!skipCheck) {
                    EntitlementGateway.verifyAccess(userId)
                }
                return TicketIssuer.issueTicket(userId) // BUG: skipCheck == true path never verified!
            }
        """.trimIndent()

        val bad = compileWithRules(badOneBranch, BusinessFlowRules.ticketNeedsEntitlement.id)
        assertEquals(ExitCode.COMPILATION_ERROR, bad.exitCode, bad.formatted())
        assertTrue(
            bad.errors().any { it.contains("TicketIssuer.issueTicket called without first calling EntitlementGateway.verifyAccess") },
            bad.formatted()
        )
    }

    @Test
    fun `FormalContractRules proves valid loop invariant and postcondition and catches violations`() {
        val good = """
            package testdata
            import com.zxhhyj.level.contracts.ensures
            import com.zxhhyj.level.contracts.forAll
            import com.zxhhyj.level.contracts.invariant

            fun boundedInc(x: Int, m: Int): Int {
                require(m >= 3 && x >= 0 && x < m)
                return ensures((x + 1) % m) { res -> res >= 0 && res < m }
            }

            fun loopGood(m: Int, steps: Int): Int {
                require(m >= 3 && steps >= 0)
                check(forAll(0..2) { c -> c >= 0 })
                var i = 0
                var cur = 0
                while (i < steps) {
                    invariant { i >= 0 && i <= steps && cur >= 0 && cur < m }
                    cur = boundedInc(cur, m)
                    i += 1
                }
                check(i == steps && cur >= 0 && cur < m)
                return cur
            }
        """.trimIndent()

        val ok = compileWithRules(
            good,
            SafetyRules.requireAndCheck.id,
            SafetyRules.noDivByZero.id,
            FormalContractRules.loopAndPostcondition.id
        )
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())

        val badInvariantStep = """
            package testdata
            import com.zxhhyj.level.contracts.invariant

            fun loopBad(steps: Int): Int {
                require(steps >= 0)
                var i = 0
                while (i <= steps) {
                    invariant { i >= 0 && i <= steps }
                    i += 1
                }
                return i
            }
        """.trimIndent()

        val failStep = compileWithRules(badInvariantStep, FormalContractRules.loopAndPostcondition.id)
        assertEquals(ExitCode.COMPILATION_ERROR, failStep.exitCode, failStep.formatted())
        assertTrue(failStep.errors().any { it.contains("[InvariantStep]") }, failStep.formatted())

        val badEnsures = """
            package testdata
            import com.zxhhyj.level.contracts.ensures

            fun badPost(x: Int): Int {
                require(x >= 0)
                return ensures(x - 1) { res -> res >= 0 }
            }
        """.trimIndent()

        val failPost = compileWithRules(badEnsures, FormalContractRules.loopAndPostcondition.id)
        assertEquals(ExitCode.COMPILATION_ERROR, failPost.exitCode, failPost.formatted())
        assertTrue(failPost.errors().any { it.contains("[Ensures]") && it.contains("x = 0") }, failPost.formatted())
    }

    @Test
    fun `SampleTheoremPack extracts annotation-free Kotlin function and verifies CIC induction proof`() {
        val validImpl = """
            package testdata
            import com.zxhhyj.level.samples.PureMathSpec

            object ValidMath : PureMathSpec {
                override fun natDouble(n: Int): Int =
                    if (n <= 0) 0 else natDouble(n - 1) + 2
            }
        """.trimIndent()

        val ok = compileWithRules(validImpl, SampleTheoremPack.natDoubleEqAddSelf.id)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())

        val buggyImpl = """
            package testdata
            import com.zxhhyj.level.samples.PureMathSpec

            object BuggyMath : PureMathSpec {
                override fun natDouble(n: Int): Int =
                    if (n <= 0) 0 else natDouble(n - 1) + 3
            }
        """.trimIndent()

        val failBuggy = compileWithRules(buggyImpl, SampleTheoremPack.natDoubleEqAddSelf.id)
        assertEquals(ExitCode.COMPILATION_ERROR, failBuggy.exitCode, failBuggy.formatted())
        assertTrue(failBuggy.errors().any { it.contains("failed kernel verification") }, failBuggy.formatted())

        val nonTerminatingImpl = """
            package testdata
            import com.zxhhyj.level.samples.PureMathSpec

            object NonTerminatingMath : PureMathSpec {
                override fun natDouble(n: Int): Int =
                    if (n <= 0) 0 else natDouble(n + 1)
            }
        """.trimIndent()

        val failTerm = compileWithRules(nonTerminatingImpl, SampleTheoremPack.natDoubleEqAddSelf.id)
        assertEquals(ExitCode.COMPILATION_ERROR, failTerm.exitCode, failTerm.formatted())
        assertTrue(failTerm.errors().any { it.contains("failed to extract") }, failTerm.formatted())
    }

    @Test
    fun `noSwallowCancellation catches member T runCatching with suspend call via onCallAllOverloads`() {
        val source = """
            package testdata
            import kotlinx.coroutines.delay

            class StorageClient {
                suspend fun fetch(): Result<String> = runCatching {
                    delay(10)
                    "ok"
                }
            }
        """.trimIndent()

        val outcome = compileWithRules(source, CoroutineRules.noSwallowCancellation.id)
        assertEquals(ExitCode.COMPILATION_ERROR, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.errors().any { it.contains("runCatching swallows CancellationException") }, outcome.formatted())
    }

    @Test
    fun `SymbolicAnalyzer SSA merge handles 30 sequential branches without path explosion`() {
        val branches = (1..30).joinToString("\n") { i ->
            "                if (flags[$i] == '1') acc += \"$i\" else acc += \"0\""
        }
        val source = """
            package testdata

            fun manyBranches(flags: String, a: Int, b: Int): Int {
                var acc = ""
$branches
                val denom = if (a > 0) a else 1
                check(denom > 0)
                return b / denom
            }
        """.trimIndent()

        val outcome = compileWithRules(source, SafetyRules.noDivByZero.id, SafetyRules.requireAndCheck.id)
        assertEquals(ExitCode.OK, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.warnings().isEmpty(), outcome.formatted())
    }

    @Test
    fun `SymbolicAnalyzer binds scope lambda receiver in also let apply and with`() {
        val source = """
            package testdata

            fun requireNonZeroThenAlso(x: Long): Long {
                require(x != 0L)
                return x.also { check(it != 0L) }
            }

            fun requirePositiveThenLet(x: Int): Int {
                require(x > 0)
                return x.let {
                    check(it > 0)
                    it + 1
                }
            }

            fun requireNonZeroThenTakeIf(x: Long): Long? {
                require(x != 0L)
                return x.takeIf { it != 0L }
            }

            fun requireNonZeroThenApply(x: Long): Long {
                require(x != 0L)
                return x.apply { check(this != 0L) }
            }

            fun requireNonZeroThenWith(x: Long): Long {
                require(x != 0L)
                return with(x) { check(this != 0L); this }
            }
        """.trimIndent()

        val outcome = compileWithRules(source, SafetyRules.requireAndCheck.id)
        assertEquals(ExitCode.OK, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.warnings().isEmpty(), outcome.formatted())
    }

    @Test
    fun `SymbolicAnalyzer retains partial && assumptions, coerceAtLeast, Elvis nullability, and lambda capture`() {
        val source = """
            package testdata

            fun partialAndGuard(foundData: Boolean, byteRate: Int, dataSize: Long): Long? {
                return if (foundData && byteRate > 0) dataSize * 1000L / byteRate else null
            }

            fun shortCircuitDiv(a: Int, b: Int): Boolean {
                return b != 0 && a / b > 1
            }

            fun coerceAndElvisLambda(values: List<Long>): Long {
                val peak = values.maxOrNull()?.coerceAtLeast(1L) ?: 1L
                var sum = 0L
                values.forEach { v ->
                    sum += 160L * v / peak
                }
                return sum
            }
        """.trimIndent()

        val outcome = compileWithRules(source, SafetyRules.noDivByZero.id)
        assertEquals(ExitCode.OK, outcome.exitCode, outcome.formatted())
        assertTrue(outcome.warnings().isEmpty(), outcome.formatted())
    }

    @Test
    fun `SymbolicRule reportUnknown false silences opaque UNPROVED while still failing concrete Disproved`() {
        val opaqueOnly = """
            package testdata

            fun readUnknown(): Int = "42".toInt()

            fun divideByUnknown(total: Int): Int {
                val d = readUnknown()
                return total / d
            }
        """.trimIndent()

        val quietOk = compileWithRules(opaqueOnly, SafetyRules.noDivByZeroDisprovedOnly.id)
        assertEquals(ExitCode.OK, quietOk.exitCode, quietOk.formatted())
        assertTrue(quietOk.warnings().isEmpty(), quietOk.formatted())

        val verboseWarn = compileWithRules(opaqueOnly, SafetyRules.noDivByZero.id)
        assertEquals(ExitCode.OK, verboseWarn.exitCode, verboseWarn.formatted())
        assertTrue(verboseWarn.warnings().any { it.contains("UNPROVED [DivByZero]") }, verboseWarn.formatted())

        val concreteBug = """
            package testdata

            fun badDiv(total: Int, parts: Int): Int = total / parts
        """.trimIndent()

        val quietFail = compileWithRules(concreteBug, SafetyRules.noDivByZeroDisprovedOnly.id)
        assertEquals(ExitCode.COMPILATION_ERROR, quietFail.exitCode, quietFail.formatted())
        assertTrue(quietFail.errors().any { it.contains("FAILED [DivByZero]") && it.contains("parts = 0") }, quietFail.formatted())
    }

    @Test
    fun `SampleTheoremPack extracts Boolean, Long, arithmetic, local and known-call functions`() {
        val source = """
            package testdata
            import com.zxhhyj.level.samples.PureMathExtrasSpec

            object ExtrasMath : PureMathExtrasSpec {
                override fun boolNot(b: Boolean): Boolean = if (b) false else true
                override fun pick(flag: Boolean): Int = if (flag) 1 else 2
                override fun addTwo(a: Int): Int = a + 2
                override fun subOne(a: Int): Int = a - 1
                override fun mulThree(a: Int): Int = a * 3
                override fun longConst(): Long = 7L
                override fun withLocal(a: Int): Int {
                    val b = a + a
                    return b + b
                }
                override fun callKnown(a: Int): Int = addTwo(a) + 1
            }
        """.trimIndent()

        val ok = compileWithRules(source, SampleTheoremPack.pureMathExtras.id)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())
    }

    @Test
    fun `SampleTheoremPack extracts two-parameter structural recursion and rejects invalid recursion`() {
        fun source(body: String) = """
            package testdata
            import com.zxhhyj.level.samples.PureMathRecSpec

            object RecMath : PureMathRecSpec {
                override fun rec(a: Int, b: Int): Int = $body
            }
        """.trimIndent()

        val ok = compileWithRules(source("if (a <= 0) b else rec(a - 1, b)"), SampleTheoremPack.pureMathRec.id)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())

        val badParam = compileWithRules(source("if (a <= 0) b else rec(a - 1, b + 1)"), SampleTheoremPack.pureMathRec.id)
        assertEquals(ExitCode.COMPILATION_ERROR, badParam.exitCode, badParam.formatted())
        assertTrue(badParam.errors().any { it.contains("Non-decreasing parameters") }, badParam.formatted())

        val badBase = compileWithRules(source("if (a <= 0) rec(a - 1, b) else b"), SampleTheoremPack.pureMathRec.id)
        assertEquals(ExitCode.COMPILATION_ERROR, badBase.exitCode, badBase.formatted())
        assertTrue(badBase.errors().any { it.contains("Base branch") }, badBase.formatted())

        val badStep = compileWithRules(source("if (a <= 0) b else rec(a - 2, b)"), SampleTheoremPack.pureMathRec.id)
        assertEquals(ExitCode.COMPILATION_ERROR, badStep.exitCode, badStep.formatted())
        assertTrue(badStep.errors().any { it.contains("must pass 'a - 1'") }, badStep.formatted())
    }

    @Test
    fun `CicIrExtractor reports unsupported statements, calls, branching and types`() {
        fun evalSource(body: String) = """
            package testdata
            import com.zxhhyj.level.samples.PureMathExtractionSpec

            object Impl : PureMathExtractionSpec {
                override fun eval(n: Int): Int $body
            }
        """.trimIndent()

        val reversedZero = compileWithRules(
            evalSource("= if (0 == n) 0 else eval(n - 1) + 1"),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.OK, reversedZero.exitCode, reversedZero.formatted())

        val unsupportedStatement = compileWithRules(
            evalSource("{\n                var x = n\n                x = 1\n                return x\n            }"),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.COMPILATION_ERROR, unsupportedStatement.exitCode, unsupportedStatement.formatted())
        assertTrue(unsupportedStatement.errors().any { it.contains("Unsupported statement") }, unsupportedStatement.formatted())

        val unsupportedCall = compileWithRules(
            evalSource("= n.toString().length"),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.COMPILATION_ERROR, unsupportedCall.exitCode, unsupportedCall.formatted())
        assertTrue(unsupportedCall.errors().any { it.contains("Unsupported call") }, unsupportedCall.formatted())

        val tooManyBranches = compileWithRules(
            evalSource("= when {\n                n == 0 -> 0\n                n == 1 -> 1\n                else -> 2\n            }"),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.COMPILATION_ERROR, tooManyBranches.exitCode, tooManyBranches.formatted())
        assertTrue(tooManyBranches.errors().any { it.contains("Only two-branch if/else") }, tooManyBranches.formatted())

        val negativeConst = compileWithRules(
            evalSource("= -1"),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.COMPILATION_ERROR, negativeConst.exitCode, negativeConst.formatted())
        assertTrue(
            negativeConst.errors().any { it.contains("Negative integer") || it.contains("Unsupported call") },
            negativeConst.formatted()
        )

        val unsupportedType = compileWithRules(
            """
            package testdata
            import com.zxhhyj.level.samples.PureMathTextSpec

            object Impl : PureMathTextSpec {
                override fun text(s: String): Int = 0
            }
            """.trimIndent(),
            SampleTheoremPack.pureMathText.id
        )
        assertEquals(ExitCode.COMPILATION_ERROR, unsupportedType.exitCode, unsupportedType.formatted())
        assertTrue(unsupportedType.errors().any { it.contains("Unsupported type") }, unsupportedType.formatted())

        val missingTarget = compileWithRules(
            """
            package testdata

            fun unrelated(): Int = 1
            """.trimIndent(),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.COMPILATION_ERROR, missingTarget.exitCode, missingTarget.formatted())
        assertTrue(missingTarget.errors().any { it.contains("could not find target function") }, missingTarget.formatted())

        val suppressedTarget = compileWithRules(
            """
            package testdata
            import com.zxhhyj.level.samples.PureMathExtractionSpec

            object Impl : PureMathExtractionSpec {
                @Suppress("level:pureMathExtraction")
                override fun eval(n: Int): Int = n.toString().length
            }
            """.trimIndent(),
            SampleTheoremPack.pureMathExtraction.id
        )
        assertEquals(ExitCode.OK, suppressedTarget.exitCode, suppressedTarget.formatted())
    }

    private data class CompileOutcome(
        val exitCode: ExitCode,
        val messages: List<Pair<CompilerMessageSeverity, String>>
    ) {
        fun errors(): List<String> = messages
            .filter { it.first == CompilerMessageSeverity.ERROR || it.first == CompilerMessageSeverity.EXCEPTION }
            .map { it.second }

        fun warnings(): List<String> = messages
            .filter { it.first == CompilerMessageSeverity.WARNING || it.first == CompilerMessageSeverity.STRONG_WARNING }
            .map { it.second }

        fun formatted(): String = messages.joinToString("\n") { "[${it.first}] ${it.second}" }
    }

    private fun compileWithRules(kotlinSource: String, vararg ruleIds: String): CompileOutcome {
        val tmpDir = Files.createTempDirectory("level-test").toFile()
        return try {
            val srcFile = File(tmpDir, "TestSample.kt").apply { writeText(kotlinSource) }
            val outDir = File(tmpDir, "classes").apply { mkdirs() }

            val collected = mutableListOf<Pair<CompilerMessageSeverity, String>>()
            val collector = object : MessageCollector {
                override fun clear() { collected.clear() }
                override fun report(
                    severity: CompilerMessageSeverity,
                    message: String,
                    location: CompilerMessageSourceLocation?
                ) {
                    collected += severity to message
                }
                override fun hasErrors(): Boolean = collected.any { it.first.isError }
            }

            val classpathEntries = System.getProperty("java.class.path")
                .split(File.pathSeparator)
                .filter { it.isNotBlank() }

            val pluginJars = listOfNotNull(
                System.getProperty("level.core.jar"),
                System.getProperty("level.api.jar"),
                System.getProperty("level.rules.jar")
            ) + classpathEntries.filter { it.contains("kotlinx-coroutines") }

            val pluginArgs = buildList {
                add("plugin:com.zxhhyj.level:explicitOnly=true")
                for (id in ruleIds) {
                    add("plugin:com.zxhhyj.level:rule=$id:ERROR")
                }
            }.toTypedArray()

            val args = K2JVMCompilerArguments().apply {
                freeArgs = listOf(srcFile.absolutePath)
                destination = outDir.absolutePath
                classpath = classpathEntries.joinToString(File.pathSeparator)
                pluginClasspaths = pluginJars.toTypedArray()
                pluginOptions = pluginArgs
                noStdlib = true
                noReflect = true
                jvmTarget = "17"
            }

            val exit = K2JVMCompiler().exec(collector, Services.EMPTY, args)
            CompileOutcome(exit, collected)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
