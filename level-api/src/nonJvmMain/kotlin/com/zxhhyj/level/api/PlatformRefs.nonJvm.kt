package com.zxhhyj.level.api

import kotlin.reflect.KClass
import kotlin.reflect.KFunction

internal actual fun platformTypeRef(kClass: KClass<*>): TypeRef =
    TypeRef(qualifiedName = kClass.simpleName ?: "", jvmBinaryName = null)

internal actual fun platformCallableRef(fn: KFunction<*>): CallableRef =
    CallableRef(name = fn.name, ownerClassFqName = null, packageName = null, jvmSignature = null)

internal actual fun platformClassName(obj: Any): String =
    obj::class.simpleName ?: ""

internal actual fun platformClassPrefix(obj: Any): String =
    obj::class.simpleName ?: ""
