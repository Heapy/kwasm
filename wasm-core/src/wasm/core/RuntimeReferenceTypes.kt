package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.TypeSpace
import io.heapy.kwasm.binary.heapTypeSubtypeAcross

private class RuntimeHeapType(val heap: HeapType, val typeSpace: TypeSpace? = null)

private fun describeRuntimeHeapType(value: Value.Ref): RuntimeHeapType? = when (value) {
    is Value.Ref.Func ->
        if (value.index < 0) {
            RuntimeHeapType(HeapType.NoFunc)
        } else {
            val owner = value.owner ?: return RuntimeHeapType(HeapType.Func)
            if (value.index >= owner.functionCount) return null
            // An import may be declared with a supertype of its implementation.
            // Retain the defining module's projection even through a re-export.
            if (owner.isImportedFunction(value.index)) {
                val type = owner.functionType(value.index)
                val context = owner.functionTypeContext(value.index)
                val index = type.definitionIndex
                if (context != null && context.types.getOrNull(index) === type) {
                    return RuntimeHeapType(HeapType.Index(index), context.typeSpace)
                }
            }
            RuntimeHeapType(
                HeapType.Index(owner.module.functionTypeIndex(value.index)),
                owner.module.typeSpace,
            )
        }
    is Value.Ref.Extern ->
        RuntimeHeapType(if (value.handle < 0) HeapType.NoExtern else HeapType.Extern)
    is Value.Ref.Host ->
        RuntimeHeapType(if (value.value == null) HeapType.NoExtern else HeapType.Extern)
    is Value.Ref.I31 -> RuntimeHeapType(HeapType.I31)
    is Value.Ref.Gc -> {
        val objectValue = value.value ?: return RuntimeHeapType(HeapType.None)
        val owner = objectValue.owner ?: return null
        val definition = owner.typeSpace.types.getOrNull(objectValue.typeIndex) ?: return null
        val representationMatches = when (definition) {
            is StructType -> objectValue is StructObject
            is ArrayType -> objectValue is ArrayObject
            is FuncType -> false
        }
        if (!representationMatches) return null
        RuntimeHeapType(HeapType.Index(objectValue.typeIndex), owner.typeSpace)
    }
    is Value.Ref.Exn ->
        RuntimeHeapType(if (value.value == null) HeapType.NoExn else HeapType.Exn)
    is Value.Ref.AnyExtern -> RuntimeHeapType(HeapType.Any)
}

/**
 * Checks a runtime reference against a table, global, or instruction reference type.
 *
 * Indexed references carry their defining type space. Matching across modules
 * compares the closed type definitions and follows declared supertypes.
 */
internal fun Value.Ref.matchesReference(expected: RefType, typeContext: Module?): Boolean {
    if (isNullRef() && !expected.nullable) return false
    val actual = describeRuntimeHeapType(this) ?: return false

    return heapTypeSubtypeAcross(actual.typeSpace, actual.heap, typeContext?.typeSpace, expected.heap)
}

internal fun Module.runtimeHeapType(value: Value.Ref): HeapType? =
    describeRuntimeHeapType(value)?.heap

internal fun Module.referenceMatches(value: Value.Ref, expected: RefType): Boolean =
    value.matchesReference(expected, this)
