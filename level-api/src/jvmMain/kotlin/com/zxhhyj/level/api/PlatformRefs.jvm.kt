package com.zxhhyj.level.api

import kotlin.jvm.internal.CallableReference
import kotlin.jvm.internal.ClassBasedDeclarationContainer
import kotlin.reflect.KClass
import kotlin.reflect.KFunction

internal actual fun platformTypeRef(kClass: KClass<*>): TypeRef {
    val qn = kClass.qualifiedName ?: kClass.java.name
    return TypeRef(qualifiedName = qn, jvmBinaryName = kClass.java.name)
}

internal actual fun platformCallableRef(fn: KFunction<*>): CallableRef {
    if (fn is CallableReference) {
        val owner = fn.owner
        val ownerClass = (owner as? KClass<*>)?.qualifiedName
        val pkg = if (ownerClass == null && owner is ClassBasedDeclarationContainer) {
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

internal actual fun platformClassName(obj: Any): String = obj::class.java.name

internal actual fun platformClassPrefix(obj: Any): String =
    obj::class.qualifiedName ?: obj::class.java.name
