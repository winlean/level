package com.zxhhyj.level.core

import com.zxhhyj.level.api.CallableRef
import com.zxhhyj.level.api.TypeRef
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.isFileClass
import org.jetbrains.kotlin.ir.util.parentClassOrNull

@OptIn(UnsafeDuringIrConstructionAPI::class)
object SymbolMatcher {

    private val typeAliases: Map<String, Set<String>> = mapOf(
        "java.lang.Throwable" to setOf("java.lang.Throwable", "kotlin.Throwable"),
        "kotlin.Throwable" to setOf("java.lang.Throwable", "kotlin.Throwable"),
        "java.lang.Exception" to setOf("java.lang.Exception", "kotlin.Exception"),
        "kotlin.Exception" to setOf("java.lang.Exception", "kotlin.Exception"),
        "java.lang.RuntimeException" to setOf("java.lang.RuntimeException", "kotlin.RuntimeException"),
        "kotlin.RuntimeException" to setOf("java.lang.RuntimeException", "kotlin.RuntimeException"),
        "java.lang.IllegalStateException" to setOf("java.lang.IllegalStateException", "kotlin.IllegalStateException"),
        "kotlin.IllegalStateException" to setOf("java.lang.IllegalStateException", "kotlin.IllegalStateException"),
        "java.util.concurrent.CancellationException" to setOf(
            "java.util.concurrent.CancellationException",
            "kotlinx.coroutines.CancellationException",
            "kotlin.coroutines.cancellation.CancellationException"
        ),
        "kotlinx.coroutines.CancellationException" to setOf(
            "java.util.concurrent.CancellationException",
            "kotlinx.coroutines.CancellationException",
            "kotlin.coroutines.cancellation.CancellationException"
        ),
        "kotlin.coroutines.cancellation.CancellationException" to setOf(
            "java.util.concurrent.CancellationException",
            "kotlinx.coroutines.CancellationException",
            "kotlin.coroutines.cancellation.CancellationException"
        )
    )

    fun equivalentNames(fqName: String): Set<String> {
        typeAliases[fqName]?.let { return it }
        if (fqName.startsWith("kotlin.jvm.functions.Function")) {
            val suffix = fqName.removePrefix("kotlin.jvm.functions.")
            return setOf(fqName, "kotlin.$suffix")
        }
        if (fqName.startsWith("kotlin.Function") && fqName.removePrefix("kotlin.Function").all { it.isDigit() }) {
            val suffix = fqName.removePrefix("kotlin.")
            return setOf(fqName, "kotlin.jvm.functions.$suffix")
        }
        return setOf(fqName)
    }

    fun toTypeRef(type: IrType): TypeRef {
        val cls = type.classOrNull?.owner
        val fq = cls?.fqNameWhenAvailable?.asString() ?: "kotlin.Any"
        return TypeRef(qualifiedName = fq, jvmBinaryName = fq)
    }

    fun isSameType(irType: IrType, ref: TypeRef): Boolean {
        val cls = irType.classOrNull?.owner ?: return false
        val fq = cls.fqNameWhenAvailable?.asString() ?: return false
        return matchesFqName(fq, ref)
    }

    fun isSubtypeOf(irType: IrType, superRef: TypeRef): Boolean {
        val cls = irType.classOrNull?.owner ?: return false
        return isClassSubtypeOf(cls, superRef)
    }

    /**
     * Checks whether [candidateSubRef] is a subtype of (or equal to) [irSuperType].
     * For example, `canCatch<CancellationException>()` on `catch (e: Exception)` returns true
     * because `CancellationException` is a subtype of `Exception`.
     */
    fun isTypeRefSubtypeOf(candidateSubRef: TypeRef, irSuperType: IrType): Boolean {
        if (isSameType(irSuperType, candidateSubRef)) return true
        val superFq = irSuperType.classOrNull?.owner?.fqNameWhenAvailable?.asString() ?: return false
        val superEquiv = equivalentNames(superFq)
        if (candidateSubRef.qualifiedName in superEquiv || candidateSubRef.jvmBinaryName in superEquiv) {
            return true
        }
        // Load candidate JVM class to traverse its supertype chain if available on plugin classpath
        val jvmName = candidateSubRef.jvmBinaryName ?: candidateSubRef.qualifiedName
        val cls = runCatching { Class.forName(jvmName, false, this::class.java.classLoader) }.getOrNull()
        if (cls != null) {
            return jvmClassIsSubtypeOf(cls, superEquiv)
        }
        return false
    }

    fun isDisjointConcreteClass(candidateRef: TypeRef, irType: IrType): Boolean {
        val irCls = irType.classOrNull?.owner ?: return false
        if (irCls.kind == org.jetbrains.kotlin.descriptors.ClassKind.INTERFACE) return false
        val irFq = irCls.fqNameWhenAvailable?.asString() ?: return false
        val candJvm = candidateRef.jvmBinaryName ?: candidateRef.qualifiedName
        val candCls = runCatching { Class.forName(candJvm, false, this::class.java.classLoader) }.getOrNull()
            ?: return false
        if (candCls.isInterface) return false
        val irJvmCls = runCatching { Class.forName(irFq, false, this::class.java.classLoader) }.getOrNull()
            ?: return false
        if (irJvmCls.isInterface) return false
        return !irJvmCls.isAssignableFrom(candCls) && !candCls.isAssignableFrom(irJvmCls)
    }

    private fun jvmClassIsSubtypeOf(cls: Class<*>, targetNames: Set<String>): Boolean {
        val visited = HashSet<Class<*>>()
        val queue = ArrayDeque<Class<*>>()
        queue.add(cls)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            val canon = cur.canonicalName
            if (cur.name in targetNames || (canon != null && canon in targetNames)) return true
            cur.superclass?.let { queue.add(it) }
            cur.interfaces.forEach { queue.add(it) }
        }
        return false
    }

    private fun isClassSubtypeOf(cls: IrClass, target: TypeRef): Boolean {
        val visited = HashSet<IrClass>()
        val queue = ArrayDeque<IrClass>()
        queue.add(cls)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            val fq = cur.fqNameWhenAvailable?.asString()
            if (fq != null && matchesFqName(fq, target)) return true
            for (st in cur.superTypes) {
                st.classOrNull?.owner?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun matchesFqName(fq: String, ref: TypeRef): Boolean {
        val equiv = equivalentNames(fq)
        return ref.qualifiedName in equiv || (ref.jvmBinaryName != null && ref.jvmBinaryName in equiv)
    }

    fun matchesCallable(irFn: IrFunction, ref: CallableRef): Boolean {
        if (irFn.name.asString() != ref.name) return false

        val parentClass = irFn.parentClassOrNull
        val isRealClassMember = parentClass != null && !parentClass.isFileClass
        if (ref.ownerClassFqName != null) {
            if (!isRealClassMember) return false
            val irOwnerFq = parentClass?.fqNameWhenAvailable?.asString() ?: return false
            if (irOwnerFq != ref.ownerClassFqName) return false
        } else if (ref.packageName != null) {
            // Top-level or top-level extension function (may reside in IrPackageFragment or FILE_FACADE IrClass)
            if (isRealClassMember) return false
            val pkg = irFn.getPackageFragment().packageFqName.asString()
            if (pkg != ref.packageName) return false
        }

        // Check parameter count & types against JVM signature (excluding dispatch receiver, which is absent in JVM descriptors)
        val sig = ref.jvmSignature
        if (sig != null) {
            val sigParams = parseJvmParamTypes(sig)
            if (sigParams != null) {
                val nonDispatchParams = irFn.parameters.filter { it.kind != IrParameterKind.DispatchReceiver }
                if (sigParams.size != nonDispatchParams.size) return false
                for (i in sigParams.indices) {
                    val expectedFq = sigParams[i]
                    val irParamType = nonDispatchParams[i].type
                    val irParamFq = irParamType.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                    if (expectedFq != null && expectedFq != "java.lang.Object" && irParamFq != null) {
                        val expectedEquiv = equivalentNames(expectedFq)
                        if (irParamFq !in expectedEquiv && irParamFq != expectedFq) {
                            return false
                        }
                    }
                }
            }
        }

        return true
    }

    /**
     * Parses JVM method descriptor parameter types inside `(...)` into qualified dot names (or null for primitives/type vars).
     * Example: `ensureActive(Lkotlin/coroutines/CoroutineContext;)V` -> `["kotlin.coroutines.CoroutineContext"]`.
     */
    private fun parseJvmParamTypes(signature: String): List<String?>? {
        val open = signature.indexOf('(')
        val close = signature.indexOf(')')
        if (open < 0 || close <= open) return null
        val raw = signature.substring(open + 1, close)
        val out = mutableListOf<String?>()
        var i = 0
        while (i < raw.length) {
            when (raw[i]) {
                'Z', 'B', 'C', 'S', 'I', 'J', 'F', 'D' -> {
                    out += null
                    i++
                }
                '[' -> {
                    while (i < raw.length && raw[i] == '[') i++
                    if (i < raw.length && raw[i] == 'L') {
                        val semi = raw.indexOf(';', i)
                        if (semi < 0) return null
                        i = semi + 1
                    } else {
                        i++
                    }
                    out += null
                }
                'L' -> {
                    val semi = raw.indexOf(';', i)
                    if (semi < 0) return null
                    val internal = raw.substring(i + 1, semi)
                    out += internal.replace('/', '.').replace('$', '.')
                    i = semi + 1
                }
                else -> return null
            }
        }
        return out
    }
}
