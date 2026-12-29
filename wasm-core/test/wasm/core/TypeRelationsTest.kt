package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RecursionGroup
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.functionTypesEquivalent
import io.heapy.kwasm.binary.indexedHeapSubtype
import io.heapy.kwasm.binary.valueTypeSubtypeAcross
import io.heapy.kwasm.binary.valueTypesEquivalent
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TypeRelationsTest {
    @Test
    fun equalIndicesRequireAValidDefinitionInEachModule() {
        val first = module { types += StructType(emptyList()) }
        val other = module { types += FuncType(emptyList(), emptyList()) }
        val ref = RefType(HeapType.Index(0), nullable = false)
        val nullable = ref.copy(nullable = true)
        val unknown = RefType(HeapType.Index(1), nullable = false)

        assertTrue(valueTypesEquivalent(first, ref, first, ref))
        assertFalse(valueTypesEquivalent(first, ref, other, ref))
        assertFalse(valueTypesEquivalent(first, unknown, first, unknown))
        assertFalse(valueTypesEquivalent(null, ref, null, ref))
        assertTrue(valueTypeSubtypeAcross(first, ref, first, nullable))
        assertFalse(valueTypeSubtypeAcross(first, nullable, first, ref))
        assertFalse(valueTypeSubtypeAcross(first, ref, other, nullable))
        assertFalse(valueTypeSubtypeAcross(null, ref, null, ref))
        assertFalse(valueTypeSubtypeAcross(first, unknown, first, unknown))
        assertTrue(valueTypeSubtypeAcross(null, RefType(HeapType.Func, nullable = true), null, FuncRefType))
    }

    @Test
    fun bareIndexRequiresValidOriginAndKeepsTheExpectedTypeSpace() {
        val structs = module { types += StructType(emptyList()) }.typeSpace
        val functions = module { types += FuncType(emptyList(), emptyList()) }.typeSpace
        val empty = HeapType.Index(0)
        assertTrue(structs.indexedHeapSubtype(0, null, HeapType.Struct))
        assertTrue(structs.indexedHeapSubtype(0, structs, empty))
        assertTrue(functions.indexedHeapSubtype(0, null, HeapType.Func))
        assertFalse(structs.indexedHeapSubtype(0, functions, empty))
        assertFalse(structs.indexedHeapSubtype(0, null, empty))
        assertFalse(structs.indexedHeapSubtype(0, structs, HeapType.Index(-1)))
        assertFalse(structs.indexedHeapSubtype(-1, null, HeapType.Any))
        assertFalse(structs.indexedHeapSubtype(1, structs, HeapType.Struct))
    }

    @Test
    fun subtypeCanMatchAnAncestorAtADifferentIndexInAnotherModule() {
        val first = module {
            types += StructType(emptyList(), isFinal = false)
            types += StructType(emptyList(), isFinal = false, supertypes = listOf(0))
            types += StructType(emptyList(), supertypes = listOf(1))
        }
        val other = module {
            types += FuncType(emptyList(), emptyList())
            types += StructType(emptyList(), isFinal = false)
        }
        val sub = RefType(HeapType.Index(2), nullable = false)
        val parent = RefType(HeapType.Index(1), nullable = false)
        assertTrue(valueTypeSubtypeAcross(first, sub, other, parent))
        assertFalse(valueTypeSubtypeAcross(other, parent, first, sub))
    }

    @Test
    fun cyclesDoNotHideDifferentFieldsInMutuallyRecursiveTypes() {
        fun recursive(leaf: ValType) = module {
            val first = RefType(HeapType.Index(0), nullable = true)
            val second = RefType(HeapType.Index(1), nullable = true)
            types += ArrayType(FieldType(StorageType.Value(second), Mutability.CONST))
            types += StructType(
                listOf(
                    FieldType(StorageType.Value(first), Mutability.CONST),
                    FieldType(StorageType.Value(leaf), Mutability.CONST),
                ),
            )
            recursionGroups += RecursionGroup(0, 2)
        }

        val ref = RefType(HeapType.Index(0), nullable = false)
        val first = recursive(ValType.I32)
        assertTrue(valueTypesEquivalent(first, ref, recursive(ValType.I32), ref))
        assertFalse(valueTypesEquivalent(first, ref, recursive(ValType.F32), ref))
    }

    @Test
    fun deeplyNestedReferenceTypesCompareWithoutRecursingOnTheHostStack() {
        val depth = 2_000
        fun chain(leaf: ValType) = module {
            var element = leaf
            repeat(depth) { index ->
                types += ArrayType(FieldType(StorageType.Value(element), Mutability.CONST))
                element = RefType(HeapType.Index(index), nullable = true)
            }
        }

        val type = FuncType(listOf(RefType(HeapType.Index(depth - 1), nullable = true)), emptyList())
        val first = chain(ValType.I32)
        assertTrue(functionTypesEquivalent(first, type, chain(ValType.I32), type))
        assertFalse(functionTypesEquivalent(first, type, chain(ValType.I64), type))
    }

    private fun module(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(ByteArray(0)).also(ModuleValidator::validate)
}
