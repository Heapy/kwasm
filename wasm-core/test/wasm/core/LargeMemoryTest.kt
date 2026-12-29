package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.binary.MemoryType.Companion.DEFAULT_PAGE_SIZE as PAGE_SIZE
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class LargeMemoryTest {
    private val two = 1L shl 31
    private val four = 1L shl 32
    private val large = MemoryType(Limits(65_540uL, null, indexType = IndexType.I64))

    @Test
    fun signedIntAndUnsignedIntBoundariesKeepAllAddressBits() {
        val memory = MemoryInstance(large)
        assertEquals(0L, memory.capacityBytes)
        assertFailsWith<IllegalStateException> { memory.borrowBytes() }
        val host = ByteArray(22) { (it * 127 + 11).toByte() }
        for (edge in listOf(two, four)) {
            for (shift in 1..8) {
                val at = edge - shift
                memory.storeI16(at, 0x80fe)
                assertEquals(0x80fe, memory.loadU16(at))
                memory.storeI32(at, 0x8123_abcd.toInt())
                assertEquals(0x8123_abcd.toInt(), memory.loadI32(at))
                val bits = 0xff01_2345_6789_abcdUL.toLong()
                memory.storeI64(at, bits)
                assertEquals(bits, memory.loadI64(at))
                assertContentEquals("cdab8967452301ff".hexToByteArray(), memory.load(at, 8))
                memory.store(at, host, 4, 16)
                val result = ByteArray(18)
                memory.loadInto(at, result, 1, 16)
                assertContentEquals(byteArrayOf(0) + host.copyOfRange(4, 20) + byteArrayOf(0), result)
            }
        }
        assertEquals(4L * 65_536, memory.capacityBytes)
        val end = memory.byteSize
        memory.storeByte(end - 1, 77)
        memory.fill(end, 0, 0)
        memory.copyFrom(memory, end, end, 0)
        assertFailsWith<ExecutionTrap> { memory.storeI64(end - 7, -1) }
        assertFailsWith<ExecutionTrap> { memory.copyFrom(memory, end - 1, end - 1, 2) }
        assertFailsWith<ExecutionTrap> { memory.fill(end + 1, 0, 0) }
        assertFailsWith<ExecutionTrap> { memory.loadI32(-1) }
        assertFailsWith<ExecutionTrap> { memory.fill(1, Long.MAX_VALUE, 0) }
        assertEquals(77, memory.loadByte(end - 1))
    }

    @Test
    fun mixedCopiesAndOverlappingMovesMatchAContiguousOracle() {
        val memory = MemoryInstance(large)
        val flat = MemoryInstance(MemoryType(Limits(4u, null)))
        val base = four - 2 * PAGE_SIZE
        val random = Random(647)
        val bytes = random.nextBytes(4 * PAGE_SIZE)
        flat.store(0, bytes)
        memory.copyFrom(flat, 0, base, bytes.size.toLong())
        repeat(300) { iteration ->
            val length = random.nextInt(bytes.size + 1)
            val dst = random.nextInt(bytes.size - length + 1)
            if (iteration % 5 == 0) {
                val value = if (iteration % 10 == 0) 0.toByte() else random.nextInt().toByte()
                bytes.fill(value, dst, dst + length)
                memory.fill(base + dst, length.toLong(), value)
            } else {
                val src = random.nextInt(bytes.size - length + 1)
                bytes.copyInto(bytes, dst, src, src + length)
                memory.copyFrom(memory, base + src, base + dst, length.toLong())
            }
            flat.copyFrom(memory, base, 0, bytes.size.toLong())
            assertContentEquals(bytes, flat.borrowBytes(), "iteration $iteration")
        }
    }

    @Test
    fun growthDetachesBorrowsAndQuotasChargeLogicalPages() {
        val module = validatedModule {
            memories += Memory(MemoryType(Limits(1uL, null, indexType = IndexType.I64)))
        }
        val config = StoreConfig(limits = ExecutionLimits(maxMemoryBytes = 65_538L * PAGE_SIZE))
        val guest = instance(module, config)
        val memory = guest.memories.single()
        val borrow = memory.borrowBytes()
        borrow[31] = 90
        assertEquals(-1L, memory.grow(Long.MAX_VALUE))
        assertEquals(1L, memory.grow(65_536))
        borrow.fill(0)
        assertEquals(90, memory.loadByte(31))
        assertEquals(0, memory.loadByte(four))
        val sibling = Instance(guest.store, module, ResolvedImports())
        assertEquals(-1L, memory.grow(1))
        assertEquals(-1L, sibling.memories.single().grow(1))
        assertEquals(65_537L, memory.grow(0))
        assertEquals(65_538L * 65_536, guest.store.storageStats().memoryBytes)
        assertEquals(2L * 65_536, guest.store.storageStats().memoryCapacityBytes)
        memory.fill(0, memory.byteSize, -1)
        assertEquals(1L * 65_536, guest.store.storageStats().memoryCapacityBytes)
        memory.storeByte(four, 5)
        assertEquals(2L * 65_536, guest.store.storageStats().memoryCapacityBytes)
        assertEquals(5, memory.loadByte(four))
        assertEquals(255, memory.loadByte(31))
    }

    @Test
    fun replacingMoreRawPagesThanTheLookupCacheEvictsEveryOldValue() {
        val memory = MemoryInstance(large)
        val base = two - 1_100L * PAGE_SIZE
        repeat(1_100) { i -> memory.storeI32(base + i * PAGE_SIZE, i + 1) }
        repeat(1_100) { i -> assertEquals(i + 1, memory.loadI32(base + i * PAGE_SIZE)) }
        memory.fill(base + PAGE_SIZE, 1_098L * PAGE_SIZE, 7)
        assertEquals(2L * 65_536, memory.capacityBytes)
        assertEquals(1, memory.loadI32(base))
        assertEquals(1_100, memory.loadI32(two - PAGE_SIZE))
        repeat(1_098) { i -> assertEquals(0x0707_0707, memory.loadI32(base + (i + 1) * PAGE_SIZE)) }
    }

    @Test
    fun extremeSizesNeverWrapTheEndOrTheStoreBudget() {
        val pages = Long.MAX_VALUE / PAGE_SIZE
        val memory = MemoryInstance(MemoryType(Limits(pages.toULong(), null, indexType = IndexType.I64)))
        assertEquals(pages * PAGE_SIZE, memory.byteSize)
        assertEquals(-1L, memory.grow(1))
        assertEquals(-1L, memory.grow(Long.MIN_VALUE))
        memory.fill(0, memory.byteSize, -128)
        memory.copyFrom(memory, 0, 1, memory.byteSize - 1)
        assertEquals(0x8080_8080_8080_8080uL.toLong(), memory.loadI64(memory.byteSize - 8))
        memory.storeI64(memory.byteSize - 8, 41)
        assertEquals(41L, memory.loadI64(memory.byteSize - 8))
        assertFailsWith<ExecutionTrap> { memory.loadByte(memory.byteSize) }
        assertFailsWith<InstantiationFailure> {
            MemoryInstance(MemoryType(Limits(pages.toULong() + 1uL, null, indexType = IndexType.I64)))
        }
    }

    @Test
    fun growFromFlatToSparseInvalidatesTheFastMemoryPath(): Unit = runBlocking {
        val module = validatedModule {
            memories += Memory(MemoryType(Limits(1u, null)))
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(
                Instr.Loop(BlockType.Single(ValType.I32), listOf(
                    I32Const(1), LocalGet(0), Instr.Load(0x28, 0, 0u), Instr.Numeric(0x6a),
                )),
            ))
        }
        val guest = instance(module)
        val memory = guest.memories.single()
        memory.storeI32(0, 9)
        assertEquals(listOf(Value.I32(10)), guest.invokeFunction(0, listOf(Value.I32(0))))
        assertTrue(guest.store.registerEntries > 0)
        val before = guest.store.registerEntries
        assertEquals(1L, memory.grow(65_535))
        memory.storeI32(four - 4, 99)
        assertEquals(-1L, memory.grow(1))
        assertEquals(listOf(Value.I32(100)), guest.invokeFunction(0, listOf(Value.I32(-4))))
        assertEquals(before, guest.store.registerEntries)
        assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, listOf(Value.I32(-3))) }
    }

    @Test
    fun memory64GuestUsesLongBulkLengthsAndUnalignedVectorOperands(): Unit = runBlocking {
        val bytes = ByteArray(16) { (it + 1).toByte() }
        val module = validatedModule {
            memories += Memory(large)
            memories += Memory(large)
            dataSegments += DataSegment(DataMode.Active(0, listOf(I64Const(four + 1))), byteArrayOf(77))
            dataSegments += DataSegment(DataMode.Passive, bytes)
            dataCount = 2
            types += FuncType(emptyList(), listOf(ValType.I64, ValType.I64))
            functions += Function(0, emptyList(), listOf(
                I64Const(0), I32Const(0x88), I64Const(four + 1), Instr.MemoryFill(0),
                I64Const(1), I64Const(0), I64Const(four + 2), Instr.MemoryCopy(1, 0),
                I64Const(two - 7), I32Const(0), I32Const(16), Instr.MemoryInit(1, 0),
                I64Const(four - 5), I64Const(two - 7),
                Instr.Simd.Memory(checkNotNull(SimdOperator.fromCode(0)), 0, 0, 0u),
                Instr.Simd.Memory(checkNotNull(SimdOperator.fromCode(11)), 0, 0, 0u),
                I64Const(1), Instr.MemoryGrow(), Instr.MemorySize(),
            ))
            types += FuncType(listOf(ValType.I64), listOf(ValType.I64))
            functions += Function(1, emptyList(), listOf(LocalGet(0), Instr.Load(0x29, 0, 1u)))
        }
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            val guest = instance(module, StoreConfig(fuelEnabled = true, initialFuel = 200, instructionCosts = costs))
            assertEquals(listOf(Value.I64(65_540L), Value.I64(65_541L)), guest.invokeFunction(0, emptyList()))
            assertContentEquals(bytes, guest.memories[0].load(four - 5, 16))
            assertEquals(0x88, guest.memories[1].loadByte(four + 1))
            assertEquals(77, guest.memories[1].loadByte(four + 2))
            assertEquals(0, guest.memories[1].loadByte(four + 3))
            assertEquals(listOf(Value.I64(0x0807_0605_0403_0201L)), guest.invokeFunction(1, listOf(Value.I64(four - 6))))
            assertFailsWith<ExecutionTrap> { guest.invokeFunction(1, listOf(Value.I64(-1L))) }
        }
    }
}
