package com.zxhhyj.level.api

import kotlin.jvm.internal.CallableReference
import kotlin.reflect.KClass
import kotlin.reflect.KFunction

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
        fun from(kClass: KClass<*>): TypeRef {
            val qn = kClass.qualifiedName ?: kClass.java.name
            return TypeRef(qualifiedName = qn, jvmBinaryName = kClass.java.name)
        }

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
    val jvmSignature: String?
) {
    companion object {
        fun from(fn: KFunction<*>): CallableRef {
            if (fn is CallableReference) {
                val owner = fn.owner
                val ownerClass = (owner as? KClass<*>)?.qualifiedName
                val pkg = if (ownerClass == null && owner is kotlin.jvm.internal.ClassBasedDeclarationContainer) {
                    owner.jClass.`package`?.name
                } else {
                    null
                }
                return CallableRef(
                    name = fn.name,
                    ownerClassFqName = ownerClass,
                    packageName = pkg,
                    jvmSignature = fn.signature
                )
            }
            return CallableRef(
                name = fn.name,
                ownerClassFqName = null,
                packageName = null,
                jvmSignature = null
            )
        }
    }
}

data class LevelDiagnostic(
    val ruleId: String,
    val severity: Severity,
    val message: String,
    val element: LevelElement?,
    val details: String? = null
)
