package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class MemoryAccessTest {
    private val type = MemoryType(Limits(1u, 32u))

    @Test
    fun rangeCopiesCheckBothEndsWithoutPartialWrites() {
        val memory = MemoryInstance(type)
        val end = memory.byteSize.toLong()
        val host = byteArrayOf(91, 1, 2, 3, 92)
        memory.store(end - 3, host, 1, 3)
        memory.store(end, host, host.size, 0)
        memory.loadInto(end, host, host.size, 0)
        memory.loadInto(end - 3, host, 0, 3)
        assertContentEquals(byteArrayOf(1, 2, 3, 3, 92), host)
        val before = host.copyOf()
        for (addr in listOf(-1L, end - 2, Long.MAX_VALUE)) {
            assertFailsWith<ExecutionTrap> { memory.store(addr, host, 1, 3) }
            assertFailsWith<ExecutionTrap> { memory.loadInto(addr, host, 1, 3) }
            assertFailsWith<ExecutionTrap> { memory.fill(addr, 3, 4) }
        }
        for (offset in listOf(-1, 3, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { memory.store(end - 3, host, offset, 3) }
            assertFailsWith<IllegalArgumentException> { memory.loadInto(end - 3, host, offset, 3) }
        }
        assertContentEquals(before, host)
        assertContentEquals(byteArrayOf(1, 2, 3), memory.load(end - 3, 3))
    }

    @Test
    fun unalignedScalarAccessIsLittleEndianWithAtomicBoundsChecks() {
        val memory = MemoryInstance(type)
        val end = memory.byteSize.toLong()
        memory.storeI64(1, 0xFFEEDDCCBBAA9988uL.toLong())
        assertEquals(0xBBAA, memory.loadU16(3))
        assertEquals(0xDDCCBBAAu.toInt(), memory.loadI32(3))
        assertEquals(0xFFEEDDCCBBAA9988uL.toLong(), memory.loadI64(1))
        memory.storeI16(end - 2, 0x1FEDC)
        assertEquals(0xFEDC, memory.loadU16(end - 2))
        memory.storeI32(end - 4, Int.MIN_VALUE)
        assertFailsWith<ExecutionTrap> { memory.storeI64(end - 7, -1) }
        assertFailsWith<ExecutionTrap> { memory.storeI32(end - 3, -1) }
        assertFailsWith<ExecutionTrap> { memory.storeI16(end - 1, -1) }
        assertEquals(Int.MIN_VALUE, memory.loadI32(end - 4))
        assertEquals(128, memory.loadByte(end - 1))
    }

    @Test
    fun memoryCopyHandlesOverlappingImportsInEitherDirectionAndTrapsBeforeWriting(): Unit = runBlocking {
        val module = ModuleBuilder().apply {
            types += FuncType(List(3) { ValType.I32 }, emptyList())
            repeat(2) { imports += Import("m", "shared", ImportDesc.Memory(type)) }
            functions += Function(0, emptyList(), listOf(
                Instr.FcIndex(0x20, 0), Instr.FcIndex(0x20, 1), Instr.FcIndex(0x20, 2), Instr.MemoryCopy(1, 0),
            ))
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        val memory = MemoryInstance(type)
        val guest = Instance(module, ResolvedImports(memories = listOf(memory, memory)))
        suspend fun move(dst: Int, src: Int, count: Int) {
            guest.invokeFunction(0, listOf(Value.I32(dst), Value.I32(src), Value.I32(count)))
        }
        try {
            memory.store(0, byteArrayOf(1, 2, 3, 4, 5))
            move(1, 0, 4)
            assertContentEquals(byteArrayOf(1, 1, 2, 3, 4), memory.load(0, 5))
            move(0, 1, 4)
            val expected = byteArrayOf(1, 2, 3, 4, 4)
            assertContentEquals(expected, memory.load(0, 5))
            move(memory.byteSize, memory.byteSize, 0)
            assertFailsWith<ExecutionTrap> { move(0, memory.byteSize - 1, 2) }
            assertFailsWith<ExecutionTrap> { move(memory.byteSize - 1, 0, 2) }
            assertFailsWith<ExecutionTrap> { move(0, 0, -1) }
            assertContentEquals(expected, memory.load(0, 5))
            assertEquals(0, memory.loadByte(memory.byteSize - 1L))
        } finally {
            guest.store.cancel()
        }
    }
}
