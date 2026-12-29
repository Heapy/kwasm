package io.heapy.kwasm

import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Table
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class StorageBudgetTest {
    private val memory = MemoryType(Limits(1u, null))
    private val table = TableType(FuncRefType, Limits(1u, null))

    private fun store(pages: Long = 3, elements: Long = 3) =
        Store(StoreConfig(limits = ExecutionLimits(maxMemoryBytes = pages * 65_536, maxTableElements = elements)))

    private fun module(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(ByteArray(0)).also(ModuleValidator::validate)

    private val grow = module {
        memories += Memory(memory)
        tables += Table(table)
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(0, emptyList(), listOf(Instr.I32Const(1), Instr.MemoryGrow()))
        functions += Function(0, emptyList(), listOf(
            Instr.RefNull(HeapType.Func), Instr.I32Const(1), Instr.TableGrow(0),
        ))
    }

    @Test
    fun hostResultLimitsCanBeZeroButNeverNegative() {
        val empty = Store(StoreConfig(maxPendingHostBytes = 0, maxPendingHostResults = 0))
        assertEquals(StorageStats(0, 0, 0, 0, 0), empty.storageStats())
        assertFailsWith<IllegalArgumentException> { StoreConfig(maxPendingHostResults = -1) }
        assertFailsWith<IllegalArgumentException> { StoreConfig(maxPendingHostBytes = -1) }
    }

    @Test
    fun sparePagesArePrivateZeroedAndNeverAuthorizeGrowth() {
        val store = store(pages = 7)
        val memory = Instance(store, grow, ResolvedImports()).memories.single()
        val page = MemoryType.DEFAULT_PAGE_SIZE
        val old = memory.borrowBytes()
        old[0] = 77
        repeat(4) { assertEquals(it + 1L, memory.grow(1)) }
        old[0] = 0
        assertEquals(77, memory.loadByte(0))
        assertEquals(5L * 65_536, store.storageStats().memoryBytes)
        assertEquals(6L * 65_536, store.storageStats().memoryCapacityBytes)
        assertEquals(6L * page, store.storageStats().memoryCapacityBytes)
        val end = 5L * page
        assertFailsWith<ExecutionTrap> { memory.loadByte(end) }
        assertFailsWith<ExecutionTrap> { memory.storeByte(end, 123) }
        assertFailsWith<ExecutionTrap> { memory.readRegion(end, 1) { _, _, _ -> error("invalid read") } }
        val allocation = memory.buffer
        allocation[memory.byteSize.toInt()] = 123
        assertEquals(5, memory.grow(1))
        assertSame(allocation, memory.buffer)
        assertEquals(0, memory.loadByte(end))
        assertEquals(6, memory.grow(1))
        assertEquals(7L * 65_536, memory.capacityBytes)
        assertEquals(-1, memory.grow(1))
        assertEquals(77, memory.loadByte(0))
        store.cancel()
    }

    @Test
    fun borrowingTrimsSparePagesAndDetachesOnSubsequentGrowth() {
        val store = store(pages = 12)
        val memory = Instance(store, grow, ResolvedImports()).memories.single()
        memory.grow(3)
        memory.grow(1)
        assertEquals(6L * 65_536, store.storageStats().memoryCapacityBytes)
        val view = memory.borrowBytes()
        assertEquals(5 * MemoryType.DEFAULT_PAGE_SIZE, view.size)
        assertEquals(5L * 65_536, store.storageStats().memoryCapacityBytes)
        assertSame(view, memory.borrowBytes())
        view[8] = 92
        assertEquals(5, memory.grow(1))
        view[8] = 0
        assertEquals(92, memory.loadByte(8))
        store.cancel()
    }

    @Test
    fun guestAndHostGrowthConsumeOneBudgetAndFailedGrowsLeaveStorageIntact(): Unit = runBlocking {
        val store = store()
        val first = Instance(store, grow, ResolvedImports())
        val second = Instance(store, grow, ResolvedImports())
        assertEquals(StorageStats(2, 2L * 65_536, 2, 2, 2), store.storageStats())
        assertEquals(listOf(Value.I32(1)), first.invokeFunction(0))
        assertEquals(listOf(Value.I32(1)), second.invokeFunction(1))
        val buffer = second.memories.single().borrowBytes()
        buffer[0] = 77
        assertEquals(listOf(Value.I32(-1)), second.invokeFunction(0))
        assertEquals(listOf(Value.I32(-1)), first.invokeFunction(1))
        assertEquals(-1, second.memories.single().grow(1))
        assertEquals(-1, first.tables.single().grow(1, Value.NULL_FUNC))
        assertEquals(1, second.memories.single().grow(0))
        assertEquals(1, first.tables.single().grow(0, Value.NULL_FUNC))
        assertSame(buffer, second.memories.single().borrowBytes())
        assertEquals(77, second.memories.single().loadByte(0))
        assertEquals(StorageStats(2, 3L * 65_536, 2, 3, 3), store.storageStats())
        assertEquals(3L * MemoryType.DEFAULT_PAGE_SIZE, store.storageStats().memoryBytes)
        assertFailsWith<InstantiationFailure> { Instance(store, grow, ResolvedImports()) }
        assertEquals(StorageStats(2, 3L * 65_536, 2, 3, 3), store.storageStats())
    }

    @Test
    fun importedAliasesAndReexportsAreChargedOnceAndConfinedToOneStore() {
        val owner = store()
        val memory = MemoryInstance(memory)
        val table = TableInstance(table)
        val consumer = module {
            repeat(2) { n ->
                imports += Import("m", "memory$n", ImportDesc.Memory(this@StorageBudgetTest.memory))
                imports += Import("m", "table$n", ImportDesc.Table(this@StorageBudgetTest.table))
            }
        }
        val imports = ResolvedImports(memories = List(2) { memory }, tables = List(2) { table })
        assertEquals(1, memory.grow(1))
        assertEquals(1, table.grow(1, Value.NULL_FUNC))
        val tooSmall = store(pages = 1)
        assertFailsWith<InstantiationFailure> { Instance(tooSmall, consumer, imports) }
        assertEquals(0, tooSmall.storageStats().memories)
        repeat(2) { Instance(owner, consumer, imports) }
        assertEquals(2, memory.grow(1))
        assertEquals(2, table.grow(1, Value.NULL_FUNC))
        assertEquals(-1, memory.grow(1))
        assertEquals(-1, table.grow(1, Value.NULL_FUNC))
        val stats = owner.storageStats()
        assertEquals(StorageStats(1, 3L * 65_536, 1, 3, 9), stats)
        val other = store()
        assertFailsWith<LinkException> { Instance(other, consumer, imports) }
        assertFailsWith<LinkException> {
            Instance(other, consumer, ResolvedImports(
                memories = List(2) { MemoryInstance(this.memory) }, tables = imports.tables,
            ))
        }
        assertEquals(0, other.storageStats().memories)
        assertEquals(stats, owner.storageStats())
    }

    @Test
    fun failedInitializationDoesNotBindImportsOrChargeLocalStorage() {
        val bad = module {
            imports += Import("m", "memory", ImportDesc.Memory(memory))
            tables += Table(table)
            dataSegments += DataSegment(DataMode.Active(0, listOf(Instr.I32Const(65_536))), byteArrayOf(1))
        }
        val buffer = MemoryInstance(memory)
        val imports = ResolvedImports(memories = listOf(buffer))
        val owner = store(1, 1)
        assertFailsWith<InstantiationFailure> { Instance(owner, bad, imports) }
        assertEquals(StorageStats(0, 0, 0, 0, 0), owner.storageStats())
        Instance(owner, grow, ResolvedImports())
        val consumer = module { this.imports += Import("m", "memory", ImportDesc.Memory(memory)) }
        Instance(store(), consumer, imports)
        assertEquals(1, buffer.grow(1))
    }

    @Test
    fun zeroLimitsAndMultipleDeclarationsAreCheckedBeforeAllocation() {
        assertFailsWith<IllegalArgumentException> { store(-1, 0) }
        assertFailsWith<IllegalArgumentException> { store(0, -1) }
        val empty = store(0, 0)
        val zero = module {
            memories += Memory(MemoryType(Limits(0u, null)))
            tables += Table(TableType(FuncRefType, Limits(0u, null)))
        }
        val guest = Instance(empty, zero, ResolvedImports())
        assertEquals(-1, guest.memories.single().grow(1))
        assertEquals(-1, guest.tables.single().grow(1, Value.NULL_FUNC))
        val pair = module {
            repeat(2) {
                memories += Memory(memory)
                tables += Table(table)
            }
        }
        for (limit in listOf(store(1, 2), store(2, 1))) {
            val failure = assertFailsWith<InstantiationFailure> { Instance(limit, pair, ResolvedImports()) }
            assertTrue("limit" in failure.message.orEmpty())
            assertEquals(StorageStats(0, 0, 0, 0, 0), limit.storageStats())
        }
    }
}
