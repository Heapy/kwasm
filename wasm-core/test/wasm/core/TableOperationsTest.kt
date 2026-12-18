package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.ExternRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.TableCopy
import io.heapy.kwasm.binary.Instr.TableFill
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class TableOperationsTest {
    @Test
    fun nonNullableHostTablesNeedEveryInitialSlotBeforeLinking() {
        val type = TableType(RefType(HeapType.I31, false), Limits(2u, 4u))
        val table = TableInstance(type)
        val consumer = module { imports += Import("m", "t", ImportDesc.Table(type)) }
        val linker = Linker().defineTable("m", "t", table)
        val imports = ResolvedImports(tables = listOf(table))
        val reference = Value.Ref.I31(13)
        table.set(0, reference)
        table.set(0, reference)
        assertEquals(2, table.grow(1, reference))
        assertSame(reference, table.get(0))
        assertSame(reference, table.get(2))
        val failures = listOf(
            assertFailsWith<LinkException> { linker.instantiate(consumer) },
            assertFailsWith<LinkException> { Instance(consumer, imports) },
        )
        for (failure in failures) {
            assertEquals("m", failure.importModule)
            assertEquals("t", failure.importName)
            assertTrue("uninitialized" in failure.message.orEmpty())
        }
        assertFailsWith<IllegalStateException> { table.get(1) }
        assertFailsWith<IllegalStateException> { table.refs }
        assertFailsWith<IllegalArgumentException> { table.set(1, Value.NULL_GC) }
        table.set(1, reference)
        val store = Store()
        assertSame(table, linker.instantiate(consumer, store).tables.single())
        assertSame(table, Instance(store, consumer, imports).tables.single())
        assertEquals(List(3) { reference }, table.refs.toList())
    }

    @Test
    fun growthExposesOnlyLiveValuesAndRestoringDiscardsSpareSlots() {
        val table = TableInstance(TableType(ExternRefType, Limits(0u, 4097u)))
        val references = List(4097) { Value.Ref.Host(Any()) }
        for (i in references.indices) {
            assertEquals(i, table.grow(1, references[i]))
            assertEquals(i + 1, table.size)
            assertSame(references[i], table.get(i))
            if (i < 20) {
                assertEquals(i + 1, table.refs.size)
                assertFailsWith<ExecutionTrap> { table.get(i + 1) }
                assertFailsWith<ExecutionTrap> { table.set(i + 1, references[i]) }
            }
        }
        assertEquals(-1, table.grow(1, Value.NULL_EXTERN))
        assertEquals(-1, table.grow(Int.MAX_VALUE, Value.NULL_EXTERN))
        assertEquals(-1, table.grow(-1, Value.NULL_EXTERN))
        assertEquals(4097, table.grow(0, Value.NULL_EXTERN))
        for (i in references.indices) assertSame(references[i], table.get(i))
        table.prepareSnapshotRefs(listOf(Value.NULL_EXTERN)).install()
        assertEquals(1, table.grow(8, references.last()))
        assertEquals(listOf(Value.NULL_EXTERN) + List(8) { references.last() }, table.refs.toList())
        assertEquals(9, table.grow(2, references.first()))
        assertSame(references.first(), table.get(9))
        assertSame(references.first(), table.get(10))
    }

    @Test
    fun aliasedTablesCopyInBothDirectionsAndCheckFullRangesBeforeWriting(): Unit = runBlocking {
        val type = TableType(ExternRefType, Limits(0u, 32u))
        val consumer = module {
            imports += Import("m", "a", ImportDesc.Table(type))
            imports += Import("m", "b", ImportDesc.Table(type))
            types += FuncType(List(3) { ValType.I32 }, emptyList())
            types += FuncType(listOf(ValType.I32, ExternRefType, ValType.I32), emptyList())
            val arguments = List(3) { LocalGet(it) }
            functions += Function(0, emptyList(), arguments + TableCopy(1, 0))
            functions += Function(1, emptyList(), arguments + TableFill(0))
            exports += Export("copy", ExportDesc.Function(0))
            exports += Export("fill", ExportDesc.Function(1))
        }
        val table = TableInstance(type)
        val refs = List(5) { Value.Ref.Host(Any()) }
        refs.forEach { table.grow(1, it) }
        val instance = Instance(consumer, ResolvedImports(tables = listOf(table, table)))
        suspend fun copy(dst: Int, src: Int, n: Int) {
            instance.invoke("copy", listOf(Value.I32(dst), Value.I32(src), Value.I32(n)))
        }
        suspend fun fill(dst: Int, n: Int) {
            instance.invoke("fill", listOf(Value.I32(dst), refs[4], Value.I32(n)))
        }
        copy(1, 0, 4)
        assertEquals(listOf(refs[0], refs[0], refs[1], refs[2], refs[3]), table.refs.toList())
        copy(0, 1, 4)
        assertEquals(listOf(refs[0], refs[1], refs[2], refs[3], refs[3]), table.refs.toList())
        fill(2, 2)
        assertSame(refs[4], table.get(2))
        assertSame(refs[4], table.get(3))
        val before = table.refs.toList()
        copy(5, 5, 0)
        fill(5, 0)
        assertFailsWith<WasmTrap> { copy(3, 0, 3) }
        assertFailsWith<WasmTrap> { copy(0, 3, 3) }
        assertFailsWith<WasmTrap> { copy(6, 0, 0) }
        assertFailsWith<WasmTrap> { copy(0, 0, -1) }
        assertFailsWith<WasmTrap> { fill(4, 2) }
        assertEquals(before, table.refs.toList())
    }

    private fun module(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(ByteArray(0)).also(ModuleValidator::validate)
}
