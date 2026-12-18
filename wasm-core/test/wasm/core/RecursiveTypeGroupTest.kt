package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RecursionGroup
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.Table
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.ValidationException
import io.heapy.kwasm.binary.valueTypesEquivalent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RecursiveTypeGroupTest {
    private val header = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)
    private val empty = FuncType(emptyList(), emptyList())

    private fun ref(index: Int) = RefType(HeapType.Index(index), nullable = true)
    private fun field(index: Int) = FieldType(StorageType.Value(ref(index)), Mutability.VAR)

    private fun module(build: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(build).build(header).also(ModuleValidator::validate)

    @Test
    fun emptyGroupsTakeNoTypeIndicesButStillCountTowardsTheGroupLimit() {
        val binary = header + byteArrayOf(1, 8, 3, 0x4e, 0, 0x60, 0, 0, 0x4e, 0)
        val decoded = Module.decode(binary)
        assertEquals(listOf(empty), decoded.types)
        assertEquals(
            listOf(RecursionGroup(0, 0), RecursionGroup(0, 1), RecursionGroup(1, 0)),
            decoded.recursionGroups,
        )
        assertFailsWith<ValidationException> {
            Module.decode(binary, ModuleValidationLimits(maxRecursionGroups = 2))
        }
    }

    @Test
    fun aForwardReferenceMustStayWithinItsGroup() {
        for (first in listOf(
            FuncType(listOf(ref(1)), emptyList()),
            FuncType(emptyList(), listOf(ref(1))),
            StructType(listOf(field(1))),
            ArrayType(field(1)),
        )) {
            module {
                types += first
                types += empty
                recursionGroups += RecursionGroup(0, 2)
            }
            assertFailsWith<ValidationException> {
                module {
                    types += first
                    types += empty
                    recursionGroups += RecursionGroup(0, 1)
                    recursionGroups += RecursionGroup(1, 1)
                }
            }
        }
    }

    @Test
    fun comparisonDistinguishesPositionsSiblingsAndBoundReferences() {
        val module = module {
            repeat(3) { group ->
                types += empty
                types += StructType(listOf(field(if (group == 2) 0 else group * 2)))
                recursionGroups += RecursionGroup(group * 2, 2)
            }
            types += empty
            types += empty
            recursionGroups += RecursionGroup(6, 2)
        }
        assertTrue(valueTypesEquivalent(module, ref(0), module, ref(2)))
        assertFalse(valueTypesEquivalent(module, ref(0), module, ref(4)))
        assertFalse(valueTypesEquivalent(module, ref(0), module, ref(6)))
        assertFalse(valueTypesEquivalent(module, ref(6), module, ref(7)))
    }

    @Test
    fun mutableFieldsAllowEquivalentDefinitionsButRejectStrictSubtypes() {
        module {
            types += empty
            types += empty
            types += ArrayType(field(0), isFinal = false)
            types += ArrayType(field(1), supertypes = listOf(2))
        }
        assertFailsWith<ValidationException> {
            module {
                types += StructType(emptyList(), isFinal = false)
                types += StructType(emptyList(), supertypes = listOf(0))
                types += ArrayType(field(0), isFinal = false)
                types += ArrayType(field(1), supertypes = listOf(2))
            }
        }
    }

    @Test
    fun guestImportsCheckTheEntireDeclaringGroupAtDifferentAbsoluteIndices() {
        val provider = module {
            types += empty
            types += StructType(emptyList())
            recursionGroups += RecursionGroup(0, 2)
            functions += Function(0, emptyList(), emptyList())
            exports += Export("f", ExportDesc.Function(0))
        }
        val instance = Instance(provider)
        val linker = Linker().defineInstance("provider", instance)
        fun consumer(extra: Boolean) = module {
            types += empty
            types += empty
            if (extra) {
                types += StructType(emptyList())
                recursionGroups += RecursionGroup(1, 2)
            }
            imports += Import("provider", "f", ImportDesc.Function(1))
        }
        linker.instantiate(consumer(true), instance.store)
        assertFailsWith<LinkException> { linker.instantiate(consumer(false), instance.store) }
    }

    @Test
    fun callIndirectTrapsOnAnIdenticalSignatureAtTheWrongGroupPosition(): Unit = runBlocking {
        val module = module {
            types += empty
            types += empty
            recursionGroups += RecursionGroup(0, 2)
            tables += Table(TableType(FuncRefType, Limits(1u, 1u)))
            functions += Function(0, emptyList(), emptyList())
            functions += Function(1, emptyList(), emptyList())
            functions += Function(0, emptyList(), listOf(Instr.I32Const(0), Instr.CallIndirect(0, 0)))
            exports += Export("run", ExportDesc.Function(2))
        }
        val instance = Instance(module)
        instance.tables.single().set(0, Value.Ref.Func(0, instance))
        assertEquals(emptyList(), instance.invoke("run"))
        instance.tables.single().set(0, Value.Ref.Func(1, instance))
        val trap = assertFailsWith<WasmTrap> { instance.invoke("run") }
        assertEquals(TrapKind.INDIRECT_CALL_TYPE_MISMATCH, trap.kind)
    }

    @Test
    fun indirectAndReferenceCallsAcceptTransitiveDeclaredFunctionSubtypes(): Unit = runBlocking {
        val module = module {
            types += empty.copy(isFinal = false)
            types += empty.copy(isFinal = false, supertypes = listOf(0))
            types += empty.copy(supertypes = listOf(1))
            types += empty // same signature without a declared supertype
            tables += Table(TableType(FuncRefType, Limits(1u, 1u)))
            functions += Function(2, emptyList(), emptyList())
            exports += Export("child", ExportDesc.Function(0))
            functions += Function(3, emptyList(), emptyList())
            for ((name, instructions) in listOf(
                "indirect" to listOf(Instr.I32Const(0), Instr.CallIndirect(0, 0)),
                "tail_indirect" to listOf(Instr.I32Const(0), Instr.CallIndirect(0, 0, tail = true)),
                "ref" to listOf(Instr.RefFunc(0), Instr.CallRef(0)),
                "tail_ref" to listOf(Instr.RefFunc(0), Instr.CallRef(0, tail = true)),
            )) {
                exports += Export(name, ExportDesc.Function(functions.size))
                functions += Function(3, emptyList(), instructions)
            }
        }
        val instance = Instance(module)
        instance.tables.single().set(0, Value.Ref.Func(0, instance))
        for (name in listOf("indirect", "tail_indirect", "ref", "tail_ref")) {
            assertEquals(emptyList(), instance.invoke(name))
        }
        instance.tables.single().set(0, Value.Ref.Func(1, instance))
        for (name in listOf("indirect", "tail_indirect")) {
            val trap = assertFailsWith<WasmTrap> { instance.invoke(name) }
            assertEquals(TrapKind.INDIRECT_CALL_TYPE_MISMATCH, trap.kind)
        }
    }

    @Test
    fun importedFunctionKeepsTheDefiningTypeAcrossReexports(): Unit = runBlocking {
        val provider = Instance(module {
            types += StructType(emptyList())
            types += empty.copy(isFinal = false)
            types += empty.copy(supertypes = listOf(1))
            functions += Function(2, emptyList(), emptyList())
            exports += Export("f", ExportDesc.Function(0))
        })
        val linker = Linker().defineInstance("provider", provider)
        val middle = linker.instantiate(module {
            types += empty.copy(isFinal = false)
            imports += Import("provider", "f", ImportDesc.Function(0))
            exports += Export("f", ExportDesc.Function(0))
        }, provider.store)
        linker.defineInstance("middle", middle)
        val consumer = module {
            types += empty.copy(isFinal = false)
            types += empty.copy(supertypes = listOf(0))
            imports += Import("middle", "f", ImportDesc.Function(1))
            tables += Table(TableType(ref(1), Limits(1u, 1u)))
            functions += Function(0, emptyList(), listOf(Instr.I32Const(0), Instr.CallIndirect(1, 0)))
            exports += Export("run", ExportDesc.Function(1))
        }
        for (store in listOf(provider.store, Store())) {
            val instance = linker.instantiate(consumer, store)
            instance.tables.single().set(0, Value.Ref.Func(0, instance))
            assertEquals(emptyList(), instance.invoke("run"))
        }
        val fromMiddle = linker.instantiate(consumer, provider.store)
        fromMiddle.tables.single().set(0, Value.Ref.Func(0, middle))
        assertEquals(emptyList(), fromMiddle.invoke("run"))
        assertFailsWith<LinkException> {
            linker.instantiate(module {
                types += empty
                imports += Import("provider", "f", ImportDesc.Function(0))
            }, provider.store)
        }
    }

    @Test
    fun relaxingTheHostCeilingCannotRemoveTheWasm32TableBound() {
        val max = UInt.MAX_VALUE.toULong()
        for (limits in listOf(Limits(max + 1u, null), Limits(0u, max + 1u))) {
            val module = ModuleBuilder().apply {
                tables += Table(TableType(FuncRefType, limits))
            }.build(header)
            assertFailsWith<ValidationException> {
                ModuleValidator.validate(module, ModuleValidationLimits(maxTableElements = Long.MAX_VALUE))
            }
        }
    }
}
