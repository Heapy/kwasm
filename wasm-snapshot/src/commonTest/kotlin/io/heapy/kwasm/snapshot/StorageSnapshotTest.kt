package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotParticipant
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstantiationFailure
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeHostSnapshot
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimeMemorySnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.StorageStats
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class StorageSnapshotTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (import "host" "pause" (func))
          (memory 1)
          (table 1 funcref)
          (func (export "run") (result i32 i32)
            call 0 memory.size table.size 0))
    """.trimIndent()))

    private fun store(pages: Long = 3, elements: Long = 3) = Store(StoreConfig(
        canonicalizeNaNs = true,
        limits = ExecutionLimits(maxMemoryBytes = pages * 65_536, maxTableElements = elements),
    ))

    private fun imports(park: Boolean = false) = ResolvedImports(
        functions = listOf(HostImport(module.functionType(0)) {
            if (park) awaitCancellation()
            emptyList()
        }),
    )

    private suspend fun <T> parked(
        pages: Int = 1,
        slots: Int = 1,
        capture: (Instance) -> T,
    ): T = withTimeout(10_000) {
        val source = Instance(store(), module, imports(park = true))
        source.memories.single().grow(pages - 1L)
        source.tables.single().grow(slots - 1, Value.NULL_FUNC)
        val running = async { source.invoke("run") }
        try {
            source.store.awaitSnapshotCapturable()
            capture(source)
        } finally {
            running.cancelAndJoin()
        }
    }

    @Test
    fun captureSkipsSparePagesAndRestorationDropsTheOldCapacity(): Unit = runBlocking {
        val source = Instance(store(pages = 9), module, imports(park = true))
        val memory = source.memories.single()
        memory.grow(3)
        memory.grow(1)
        val last = memory.byteSize - 1L
        memory.storeByte(last, 77)
        val running = async { source.invoke("run") }
        val bytes = try {
            withTimeout(10_000) { source.store.awaitSnapshotCapturable() }
            val detached = source.store.captureSnapshotState(source)
            assertEquals(memory.byteSize, detached.instance.memories.single().byteSize)
            KwasmSnapshot.capture(source).also {
                assertEquals(6L * 65_536, source.store.storageStats().memoryCapacityBytes)
            }
        } finally {
            running.cancelAndJoin()
        }
        val target = Instance(store(pages = 9), module, imports())
        target.memories.single().apply { grow(3); grow(1) }
        assertEquals(6L * 65_536, target.store.storageStats().memoryCapacityBytes)
        KwasmSnapshot.restore(bytes, target)
        assertEquals(5L * 65_536, target.store.storageStats().memoryCapacityBytes)
        assertEquals(77, target.memories.single().loadByte(last))
        assertEquals(listOf(Value.I32(5), Value.I32(1)), target.resume())
    }

    @Test
    fun replacementReclaimsTheOldSizesBeforeChargingTheNewOnes(): Unit = runBlocking {
        val target = Instance(store(), module, imports())
        val sibling = Instance(target.store, module, imports())
        for ((pages, slots) in listOf(2 to 1, 1 to 2, 1 to 1)) {
            val bytes = parked(pages, slots) { KwasmSnapshot.capture(it) }
            val restored = KwasmSnapshot.restore(bytes, target)
            assertEquals(
                StorageStats(2, (1L + pages) * 65_536, 2, 1L + slots, 1L + slots),
                target.store.storageStats(),
            )
            assertEquals(listOf(Value.I32(pages), Value.I32(slots)), restored.resume())
        }
        assertEquals(1, sibling.memories.single().grow(1))
        assertEquals(1, sibling.tables.single().grow(1, Value.NULL_FUNC))
        assertEquals(-1, target.memories.single().grow(1))
        assertEquals(-1, target.tables.single().grow(1, Value.NULL_FUNC))
    }

    @Test
    fun rejectsAggregateOvercommitBeforeInstallingEitherRestorePath(): Unit = runBlocking {
        for ((pages, slots) in listOf(3 to 1, 1 to 3)) {
            val bytes = parked(pages, slots) { KwasmSnapshot.capture(it) }
            val owner = store()
            Instance(owner, module, imports())
            val before = owner.storageStats()
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, owner, imports()) }
            assertEquals(before, owner.storageStats())
            val target = Instance(owner, module, imports())
            val previousMemory = target.memories.single().borrowBytes()
            previousMemory[0] = 77
            val previousStats = owner.storageStats()
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
            assertSame(previousMemory, target.memories.single().borrowBytes())
            assertEquals(77, target.memories.single().loadByte(0))
            assertEquals(previousStats, owner.storageStats())
            assertEquals(StoreStatus.Idle, owner.status.value)
            val fresh = KwasmSnapshot.restore(bytes, module, store(), imports())
            assertEquals(listOf(Value.I32(pages), Value.I32(slots)), fresh.resume())
            assertEquals(pages * 65_536L, fresh.store.storageStats().memoryBytes)
            assertEquals(slots.toLong(), fresh.store.storageStats().tableElements)
        }
    }

    @Test
    fun rejectsChangedOrNegativePoliciesBeforeInstallation(): Unit = runBlocking {
        val bytes = parked { KwasmSnapshot.capture(it) }
        for (target in listOf(store(pages = 4), store(elements = 4))) {
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, target, imports()) }
            assertEquals(StorageStats(0, 0, 0, 0, 0), target.storageStats())
        }
        val config = sectionPayloadOffset(bytes, 1)
        for (index in listOf(24, 32)) {
            val invalid = bytes.copyOf().apply { this[config + index + 7] = -1 }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(invalid, module, store(), imports()) }
        }
    }

    @Test
    fun failedRuntimeValidationRollsBackFreshStorageAndItsImportedState(): Unit = runBlocking {
        val state = parked(2, 2) { it.store.captureSnapshotState(it) }
        val invalid = RuntimeStoreSnapshot(
            state.instance, state.valueStack(), state.frames, state.pendingImport,
            state.fuel, Int.MAX_VALUE,
        )
        val target = store()
        assertFailsWith<SnapshotStateException> { target.instantiateAndRestoreSnapshot(module, imports(), invalid) }
        assertEquals(StorageStats(0, 0, 0, 0, 0), target.storageStats())
        val guest = target.instantiateAndRestoreSnapshot(module, imports(), state)
        assertEquals(listOf(Value.I32(2), Value.I32(2)), guest.resume())
        assertEquals(StorageStats(1, 2L * 65_536, 1, 2, 2), target.storageStats())
    }

    @Test
    fun anExpiredMemoryViewFailsBeforeAnyParticipantOrRuntimeUpdate(): Unit = runBlocking {
        val state = parked(pages = 2) { it.store.captureSnapshotState(it) }
        val guest = Instance(store(), module, imports())
        val store = guest.store
        val original = guest.memories.single().borrowBytes()
        original[0] = 77
        val bytes = state.instance.memories.single().bytes()
        lateinit var stale: RuntimeMemorySnapshot
        store.restoreSnapshotBytes(bytes, null) { read ->
            stale = checkNotNull(read)(0, bytes.size)
            guest
        }
        val invalid = RuntimeStoreSnapshot(
            RuntimeInstanceSnapshot(listOf(stale), state.instance.tables, emptyList(), emptyList(), emptyList()),
            state.valueStack(), state.frames, state.pendingImport, state.fuel, state.instructionsUntilCheckpoint,
        )
        val calls = mutableListOf<String>()
        val participant = object : HostSnapshotParticipant {
            override val id = "test.storage"
            override fun capture(hooks: HostSnapshotHooks?) = byteArrayOf()
            override fun prepareRestore(payload: ByteArray, hooks: HostSnapshotHooks?): HostSnapshotRestore {
                calls += "prepare"
                return HostSnapshotRestore { calls += "commit" }
            }
        }
        val host = listOf(RuntimeHostSnapshot(participant.id, byteArrayOf()))
        store.registerHostSnapshotParticipant(participant)
        assertFailsWith<IllegalStateException> { store.restoreSnapshotState(guest, invalid, host) }
        assertTrue(calls.isEmpty())
        assertEquals(StoreStatus.Idle, store.status.value)
        assertSame(original, guest.memories.single().borrowBytes())
        assertEquals(77, guest.memories.single().loadByte(0))
        store.restoreSnapshotState(guest, state, host)
        assertEquals(listOf("prepare", "commit"), calls)
        assertEquals(listOf(Value.I32(2), Value.I32(1)), guest.resume())
    }

    @Test
    fun capturedHostStateAndInstallationAlwaysUseTheSelectedInstance(): Unit = runBlocking {
        var captures = 0
        var commits = 0
        val participant = object : HostSnapshotParticipant {
            override val id = "test.owner"
            override fun capture(hooks: HostSnapshotHooks?): ByteArray {
                captures++
                return byteArrayOf(42)
            }

            override fun prepareRestore(payload: ByteArray, hooks: HostSnapshotHooks?): HostSnapshotRestore {
                assertEquals(42, payload.single().toInt())
                return HostSnapshotRestore { commits++ }
            }
        }
        lateinit var host: List<RuntimeHostSnapshot>
        val state = parked(pages = 2) { source ->
            val owner = source.store
            val sibling = Instance(owner, module, imports())
            owner.registerHostSnapshotParticipant(participant)
            owner.captureSnapshotState(source) { snapshot ->
                assertFailsWith<SnapshotStateException> { owner.captureHostSnapshotState(sibling, null) }
                assertFailsWith<InstantiationFailure> {
                    Instance(owner, Module.decode(WatComposer.compose("(module)")), ResolvedImports())
                }
                assertEquals(0, captures)
                host = owner.captureHostSnapshotState(source, null)
                assertEquals(1, captures)
                snapshot
            }
        }
        val target = Instance(store(), module, imports())
        val owner = target.store
        owner.registerHostSnapshotParticipant(participant)
        owner.addFuel(123)
        val before = owner.storageStats()
        val code = owner.codeCacheStats()
        val fuel = owner.fuel
        assertFailsWith<SnapshotStateException> { owner.restoreSnapshotState(target, state) }
        assertEquals(0, commits)
        assertEquals(StoreStatus.Idle, owner.status.value)
        assertEquals(fuel, owner.fuel)
        assertEquals(before, owner.storageStats())
        assertEquals(code, owner.codeCacheStats())
        owner.restoreSnapshotState(target, state, host)
        assertEquals(1, commits)
        assertEquals(1, owner.codeCacheStats().plannedBodies)
        assertEquals(listOf(Value.I32(2), Value.I32(1)), target.resume())
    }

    @Test
    fun preparedHostStateCannotConsumeTheSpaceReservedForRestore(): Unit = runBlocking {
        var committed = false
        fun participant(target: Instance?) = object : HostSnapshotParticipant {
            override val id = "storage"
            override fun capture(hooks: HostSnapshotHooks?) = byteArrayOf()
            override fun prepareRestore(payload: ByteArray, hooks: HostSnapshotHooks?) = HostSnapshotRestore {
                val guest = checkNotNull(target)
                assertEquals(-1, guest.memories.single().grow(1))
                assertEquals(-1, guest.tables.single().grow(1, Value.NULL_FUNC))
                assertFailsWith<IllegalStateException> { runBlocking { guest.invoke("run") } }
                assertFailsWith<SnapshotStateException> { guest.store.registerHostSnapshotParticipant(this) }
                committed = true
            }
        }
        val source = store()
        source.registerHostSnapshotParticipant(participant(null))
        val guest = Instance(source, module, imports(park = true))
        val running = async { guest.invoke("run") }
        val bytes = try {
            withTimeout(5_000) { source.awaitSnapshotCapturable() }
            KwasmSnapshot.capture(guest)
        } finally {
            running.cancelAndJoin()
        }
        val target = Instance(store(), module, imports())
        target.store.registerHostSnapshotParticipant(participant(target))
        KwasmSnapshot.restore(bytes, target).resume()
        assertTrue(committed)
        assertEquals(1, target.memories.single().grow(1))
        assertEquals(1, target.tables.single().grow(1, Value.NULL_FUNC))
    }
}
