package io.heapy.kwasm

import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BytePageMemoryTest {
    private val boundary = MemoryInstance.MAX_CONTIGUOUS_BYTES.toLong()

    private fun memory(size: Long, type: IndexType = IndexType.I64) =
        MemoryInstance(MemoryType(Limits(size.toULong(), null, indexType = type), 1uL))

    @Test
    fun crossingTheSparseThresholdDoesNotExposeSpareBytes() {
        val memory = memory(5)
        memory.storeByte(4, 17)
        val old = memory.borrowBytes()
        assertEquals(5L, memory.grow(boundary))
        old[4] = 77
        assertEquals(17, memory.loadByte(4))
        assertEquals(0, memory.loadByte(5))
        assertEquals(0, memory.loadByte(boundary + 4))
        assertFailsWith<ExecutionTrap> { memory.loadByte(boundary + 5) }
        memory.fill(boundary, 5, 42)
        val detached = memory.snapshotMemory()
        assertEquals(5, detached.runs!!.last().data!!.size)
        memory.storeByte(boundary, 3)
        val other = memory(5)
        other.prepareSnapshotBytes(detached, false).install()
        assertEquals(boundary + 5, other.grow(1))
        assertContentEquals(byteArrayOf(42, 42, 42, 42, 42, 0), other.load(boundary, 6))
    }

    @Test
    fun sparseRunsCannotSupplyBytesPastTheEnd() {
        val last = boundary / MemoryInstance.STORAGE_BLOCK_BYTES
        fun raw(size: Int) = RuntimeMemoryRun(last, 1, 0, RuntimeMemorySnapshot(ByteArray(size)))
        for (run in listOf(
            raw(1), raw(3), raw(MemoryInstance.STORAGE_BLOCK_BYTES),
            RuntimeMemoryRun(last, 1, 1), RuntimeMemoryRun(last - 1, 2, 1), RuntimeMemoryRun(last + 1, 1, 1),
        )) {
            assertFailsWith<IllegalArgumentException> { RuntimeMemorySnapshot.segmented(boundary + 2, listOf(run)) }
        }
        RuntimeMemorySnapshot.segmented(boundary + 2, listOf(raw(2)))
    }

    @Test
    fun fullIndexAndHostLimitsKeepTheLastByteAndRejectExcessGrowth() {
        for ((type, size) in listOf(IndexType.I32 to UInt.MAX_VALUE.toLong(), IndexType.I64 to Long.MAX_VALUE)) {
            val memory = memory(size - 1, type)
            assertEquals(size - 1, memory.grow(1))
            memory.fill(size - 8, 8, 11)
            memory.copyFrom(memory, size - 4, 0, 4)
            assertEquals(0x0b0b0b0b, memory.loadI32(0))
            memory.storeByte(size - 1, 99)
            assertFailsWith<ExecutionTrap> { memory.loadByte(size) }
            assertEquals(-1L, memory.grow(1))
            assertEquals(-1L, memory.grow(Long.MAX_VALUE))
            assertEquals(size, memory.grow(0))
            assertEquals(99, memory.loadByte(size - 1))
            assertEquals(size, memory.snapshotMemory().byteSize)
        }
    }
}
