package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.ContType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.TypeSpace
import io.heapy.kwasm.binary.heapTypeSubtypeAcross
import io.heapy.kwasm.binary.indexedHeapSubtype

/**
 * Checks a runtime reference against a table, global, or instruction reference type.
 *
 * Indexed references carry their defining type space. Matching across modules
 * compares the closed type definitions and follows declared supertypes.
 */
internal fun Value.Ref.matchesReference(expected: RefType, typeContext: Module?): Boolean {
    if (isNullRef() && !expected.nullable) return false
    fun matches(heap: HeapType, space: TypeSpace? = null): Boolean =
        heapTypeSubtypeAcross(space, heap, typeContext?.typeSpace, expected.heap)
    fun indexed(space: TypeSpace, index: Int): Boolean =
        space.indexedHeapSubtype(index, typeContext?.typeSpace, expected.heap)
    return when (this) {
        is Value.Ref.Func ->
            if (index < 0) {
                matches(HeapType.NoFunc)
            } else {
                val owner = this.owner ?: return matches(HeapType.Func)
                if (index >= owner.functionCount) return false
                // An import may be declared with a supertype of its implementation.
                // Retain the defining module's projection even through a re-export.
                if (owner.isImportedFunction(index)) {
                    val type = owner.functionType(index)
                    val context = owner.functionTypeContext(index)
                    val typeIndex = type.definitionIndex
                    if (context != null && context.types.getOrNull(typeIndex) === type) {
                        return indexed(context.typeSpace, typeIndex)
                    }
                }
                indexed(owner.module.typeSpace, owner.module.functionTypeIndex(index))
            }
        is Value.Ref.Extern ->
            matches(if (handle < 0) HeapType.NoExtern else HeapType.Extern)
        is Value.Ref.Host ->
            matches(if (value == null) HeapType.NoExtern else HeapType.Extern)
        is Value.Ref.I31 -> matches(HeapType.I31)
        is Value.Ref.Gc -> {
            val objectValue = value ?: return matches(HeapType.None)
            val owner = objectValue.owner ?: return false
            val definition = owner.typeSpace.types.getOrNull(objectValue.typeIndex) ?: return false
            val representationMatches = when (definition) {
                is StructType -> objectValue is StructObject
                is ArrayType -> objectValue is ArrayObject
                is FuncType, is ContType -> false
            }
            if (!representationMatches) return false
            indexed(owner.typeSpace, objectValue.typeIndex)
        }
        is Value.Ref.Cont -> {
            val continuation = value ?: return matches(HeapType.NoCont)
            val owner = continuation.owner ?: return false
            indexed(owner.module.typeSpace, continuation.typeIndex)
        }
        is Value.Ref.Exn ->
            matches(if (value == null) HeapType.NoExn else HeapType.Exn)
        is Value.Ref.AnyExtern -> matches(HeapType.Any)
    }
}
