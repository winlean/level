package com.zxhhyj.level.core

import com.zxhhyj.level.api.CallableRef
import com.zxhhyj.level.api.TypeRef
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.isFileClass
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

@OptIn(UnsafeDuringIrConstructionAPI::class)
object SymbolMatcher {

    private val aliasGroups: List<Set<String>> = listOf(
        setOf("java.lang.Object", "kotlin.Any"),
        setOf("java.lang.String", "kotlin.String"),
        setOf("java.lang.CharSequence", "kotlin.CharSequence"),
        setOf("java.lang.Comparable", "kotlin.Comparable"),
        setOf("java.lang.Number", "kotlin.Number"),
        setOf("java.lang.Integer", "kotlin.Int"),
        setOf("java.lang.Long", "kotlin.Long"),
        setOf("java.lang.Short", "kotlin.Short"),
        setOf("java.lang.Byte", "kotlin.Byte"),
        setOf("java.lang.Double", "kotlin.Double"),
        setOf("java.lang.Float", "kotlin.Float"),
        setOf("java.lang.Boolean", "kotlin.Boolean"),
        setOf("java.lang.Character", "kotlin.Char"),
        setOf("java.lang.Void", "kotlin.Unit", "kotlin.Nothing"),
        setOf("java.lang.Throwable", "kotlin.Throwable"),
        setOf("java.lang.Error", "kotlin.Error"),
        setOf("java.lang.AssertionError", "kotlin.AssertionError"),
        setOf("java.lang.Exception", "kotlin.Exception"),
        setOf("java.lang.RuntimeException", "kotlin.RuntimeException"),
        setOf("java.lang.IllegalStateException", "kotlin.IllegalStateException"),
        setOf("java.lang.IllegalArgumentException", "kotlin.IllegalArgumentException"),
        setOf("java.lang.UnsupportedOperationException", "kotlin.UnsupportedOperationException"),
        setOf("java.lang.NullPointerException", "kotlin.NullPointerException"),
        setOf("java.lang.IndexOutOfBoundsException", "kotlin.IndexOutOfBoundsException"),
        setOf("java.lang.ClassCastException", "kotlin.ClassCastException"),
        setOf("java.lang.ArithmeticException", "kotlin.ArithmeticException"),
        setOf("java.util.NoSuchElementException", "kotlin.NoSuchElementException"),
        setOf("java.util.ConcurrentModificationException", "kotlin.ConcurrentModificationException"),
        setOf(
            "java.util.concurrent.CancellationException",
            "kotlinx.coroutines.CancellationException",
            "kotlin.coroutines.cancellation.CancellationException"
        ),
        setOf("java.lang.annotation.Annotation", "kotlin.Annotation"),
        setOf("java.lang.Enum", "kotlin.Enum"),
        setOf("java.lang.Cloneable", "kotlin.Cloneable"),
        setOf("java.lang.Iterable", "kotlin.collections.Iterable", "kotlin.collections.MutableIterable"),
        setOf("java.util.Iterator", "kotlin.collections.Iterator", "kotlin.collections.MutableIterator"),
        setOf("java.util.Collection", "kotlin.collections.Collection", "kotlin.collections.MutableCollection"),
        setOf("java.util.List", "kotlin.collections.List", "kotlin.collections.MutableList"),
        setOf("java.util.ListIterator", "kotlin.collections.ListIterator", "kotlin.collections.MutableListIterator"),
        setOf("java.util.Set", "kotlin.collections.Set", "kotlin.collections.MutableSet"),
        setOf("java.util.Map", "kotlin.collections.Map", "kotlin.collections.MutableMap"),
        setOf("java.util.Map.Entry", "kotlin.collections.Map.Entry", "kotlin.collections.MutableMap.MutableEntry")
    )

    private val typeAliases: Map<String, Set<String>> = buildMap {
        for (group in aliasGroups) {
            for (name in group) {
                put(name, group)
            }
        }
    }

    fun equivalentNames(fqName: String): Set<String> {
        typeAliases[fqName]?.let { return it }
        if (fqName.startsWith("kotlin.jvm.functions.Function")) {
            val arityStr = fqName.removePrefix("kotlin.jvm.functions.Function")
            val arity = arityStr.toIntOrNull()
            if (arity != null) {
                return buildSet {
                    add(fqName)
                    add("kotlin.Function$arity")
                    if (arity >= 1) {
                        add("kotlin.coroutines.SuspendFunction${arity - 1}")
                    }
                }
            }
        }
        if (fqName.startsWith("kotlin.Function") && fqName.removePrefix("kotlin.Function").all { it.isDigit() }) {
            val suffix = fqName.removePrefix("kotlin.")
            return setOf(fqName, "kotlin.jvm.functions.$suffix")
        }
        if (fqName.startsWith("kotlin.coroutines.SuspendFunction")) {
            val arity = fqName.removePrefix("kotlin.coroutines.SuspendFunction").toIntOrNull()
            if (arity != null) {
                return setOf(fqName, "kotlin.jvm.functions.Function${arity + 1}")
            }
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
     * Resolves classes through the K2 IR [pluginContext] first so user/stdlib types work
     * identically across JVM, Android, JS, Wasm, and Native targets, falling back to JVM reflection.
     */
    fun isTypeRefSubtypeOf(
        candidateSubRef: TypeRef,
        irSuperType: IrType,
        pluginContext: IrPluginContext? = null,
        file: IrFile? = null
    ): Boolean {
        if (isSameType(irSuperType, candidateSubRef)) return true
        val superFq = irSuperType.classOrNull?.owner?.fqNameWhenAvailable?.asString() ?: return false
        val superEquiv = equivalentNames(superFq)
        if (candidateSubRef.qualifiedName in superEquiv || candidateSubRef.jvmBinaryName in superEquiv) {
            return true
        }
        if (pluginContext != null) {
            val candIrCls = resolveIrClass(candidateSubRef, pluginContext, file)
            if (candIrCls != null) {
                return isClassSubtypeOf(candIrCls, toTypeRef(irSuperType))
            }
        }
        val jvmName = candidateSubRef.jvmBinaryName ?: candidateSubRef.qualifiedName
        val cls = runCatching { Class.forName(jvmName, false, this::class.java.classLoader) }.getOrNull()
        if (cls != null) {
            return jvmClassIsSubtypeOf(cls, superEquiv)
        }
        return false
    }

    fun isDisjointConcreteClass(
        candidateRef: TypeRef,
        irType: IrType,
        pluginContext: IrPluginContext? = null,
        file: IrFile? = null
    ): Boolean {
        val irCls = irType.classOrNull?.owner ?: return false
        if (irCls.kind == ClassKind.INTERFACE) return false
        if (pluginContext != null) {
            val candIrCls = resolveIrClass(candidateRef, pluginContext, file)
            if (candIrCls != null) {
                if (candIrCls.kind == ClassKind.INTERFACE) return false
                val irTypeRef = toTypeRef(irType)
                return !isClassSubtypeOf(candIrCls, irTypeRef) && !isClassSubtypeOf(irCls, candidateRef)
            }
        }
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

    private fun resolveIrClass(
        ref: TypeRef,
        pluginContext: IrPluginContext,
        file: IrFile?
    ): IrClass? {
        val candidateClassIds = linkedSetOf<ClassId>()
        val rawNames = listOfNotNull(ref.qualifiedName, ref.jvmBinaryName).distinct()
        for (raw in rawNames) {
            if ('$' in raw) {
                val lastDotBeforeDollar = raw.lastIndexOf('.', raw.indexOf('$'))
                val pkg = if (lastDotBeforeDollar > 0) raw.substring(0, lastDotBeforeDollar) else ""
                val rel = (if (lastDotBeforeDollar > 0) raw.substring(lastDotBeforeDollar + 1) else raw).replace('$', '.')
                candidateClassIds += ClassId(FqName(pkg), FqName(rel), false)
            }
            for (equiv in equivalentNames(raw.replace('$', '.'))) {
                val parts = equiv.split('.')
                for (split in parts.size - 1 downTo 0) {
                    val pkg = parts.subList(0, split).joinToString(".")
                    val rel = parts.subList(split, parts.size).joinToString(".")
                    if (rel.isNotEmpty()) {
                        candidateClassIds += ClassId(FqName(pkg), FqName(rel), false)
                    }
                }
            }
        }
        val sourceFinder = file?.let { pluginContext.finderForSource(it) }
        val builtinsFinder = pluginContext.finderForBuiltins()
        for (classId in candidateClassIds) {
            val symbol = sourceFinder?.findClass(classId) ?: builtinsFinder.findClass(classId)
            if (symbol != null && symbol.isBound) {
                return symbol.owner
            }
        }
        return null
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
            if (parentClass == null || parentClass.isFileClass) return false
            val irOwnerFq = parentClass.fqNameWhenAvailable?.asString() ?: return false
            if (ref.ownerClassFqName !in equivalentNames(irOwnerFq)) return false
        } else if (ref.packageName != null) {
            // Top-level or top-level extension function (may reside in IrPackageFragment or FILE_FACADE IrClass)
            if (isRealClassMember) return false
            val pkg = irFn.getPackageFragment().packageFqName.asString()
            if (pkg != ref.packageName) return false
        }

        // Check parameter count & types against JVM signature (excluding dispatch receiver, which is absent in JVM descriptors)
        val sig = ref.jvmSignature
        if (sig != null && !ref.matchAllOverloads) {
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
