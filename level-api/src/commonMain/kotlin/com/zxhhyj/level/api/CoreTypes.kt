package com.zxhhyj.level.api

import kotlin.reflect.KClass
import kotlin.reflect.KFunction

internal expect fun platformTypeRef(kClass: KClass<*>): TypeRef
internal expect fun platformCallableRef(fn: KFunction<*>): CallableRef
internal expect fun platformClassName(obj: Any): String
internal expect fun platformClassPrefix(obj: Any): String

enum class Severity {
    OFF,
    WARN,
    ERROR
}

data class SourceLocation(
    val filePath: String,
    val line: Int,
    val column: Int
)

interface LevelElement {
    val location: SourceLocation?
    val description: String
}

/**
 * Strongly-typed handle to a rule declared in a [LevelRulePack].
 * Used in Gradle DSL and configuration without raw string IDs.
 */
data class RuleRef(
    val id: String,
    val packClassName: String? = null,
    val defaultSeverity: Severity = Severity.ERROR
)

/**
 * Strongly-typed reference to a Kotlin class/type, avoiding raw FQN strings.
 */
data class TypeRef(
    val qualifiedName: String,
    val jvmBinaryName: String? = null
) {
    companion object {
        fun from(kClass: KClass<*>): TypeRef = platformTypeRef(kClass)

        inline fun <reified T : Any> of(): TypeRef = from(T::class)
    }
}

/**
 * Strongly-typed reference to a Kotlin function/method resolved from a `::` callable reference.
 */
data class CallableRef(
    val name: String,
    val ownerClassFqName: String?,
    val packageName: String?,
    val jvmSignature: String?,
    val matchAllOverloads: Boolean = false
) {
    fun allOverloads(): CallableRef = copy(matchAllOverloads = true)

    companion object {
        fun from(fn: KFunction<*>): CallableRef = platformCallableRef(fn)
    }
}

data class LevelDiagnostic(
    val ruleId: String,
    val severity: Severity,
    val message: String,
    val element: LevelElement?,
    val details: String? = null
)
