package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.snapshot.CheckpointReader
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

internal fun threaded(wat: String): Module = Module.decode(
    WatComposer.compose(wat.trimIndent().replace('@', '$')), features = ModuleFeatures(threads = true),
)

private val memoryOwner = """
    (module
      (memory (export "shared") 1 4 shared)
      (func (export "notify") (param i32) (result i32)
        i32.const 0 local.get 0 memory.atomic.notify offset=8)
      (func (export "grow") (result i32) i32.const 1 memory.grow))
"""

private val memoryWorker = """
    (module
      (type @padding (array (mut i32)))
      (type @box (struct (field (mut i32))))
      (memory (import "mem" "shared") 1 4 shared)
      (func (export "wait32") (param i64) (result i32 i32 i32)
        i32.const 16 i32.const 1 i32.atomic.rmw.add drop
        i32.const 8 i32.const 0 local.get 0 memory.atomic.wait32
        i32.const 20 i32.const 1 i32.atomic.rmw.add memory.size)
      (func (export "wait64") (param i64) (result i32 i32 i32)
        i32.const 16 i32.const 1 i32.atomic.rmw.add drop
        i32.const 8 i64.const 0 local.get 0 memory.atomic.wait64
        i32.const 20 i32.const 1 i32.atomic.rmw.add memory.size)
      (func (export "change") (param i64 (ref @box)) (result i32 i32 i32)
        local.get 0 call 1
        local.get 1 i32.const 123 struct.set @box 0))
"""

private val memoryCaller = """
    (module
      (type @box (struct (field (mut i32))))
      (import "worker" "change" (func (param i64 (ref @box)) (result i32 i32 i32)))
      (func (export "forward") (param i64) (result i32 i32 i32 i32 i32) (local (ref @box))
        i32.const 77
        i32.const 91 struct.new @box local.set 1
        local.get 0 local.get 1 call 0
        local.get 1 struct.get @box 0))
"""

private class TestClock(var time: Long) : GuestThreadClock {
    override fun nowNanos(): Long = time
}

private fun importShared(index: Int, members: List<Instance>): ResolvedImports =
    when (index) {
        0 -> ResolvedImports()
        1 -> ResolvedImports(memories = members.first().memories)
        else -> ResolvedImports(functions = listOf(members[1].functionAddress(2)))
    }

internal suspend fun verifyThreadTransfer(incoming: ByteArray?): ByteArray {
    val modules = listOf(threaded(memoryOwner), threaded(memoryWorker), threaded(memoryCaller))
    val clock = TestClock(100)
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 1_000,
        limits = ExecutionLimits(maxMemoryBytes = 131_072),
    )
    val group = GuestThreads(Store(config), quantum = 32, maxThreads = 8, clock = clock)
    val limits = SnapshotLimits(maxMemories = 1, maxTotalMemoryBytes = 131_072, maxHeapObjects = 1)
    try {
        val owner = Instance(group.store, modules[0], ResolvedImports())
        val guest = Instance(group.store, modules[1], importShared(1, group.instances))
        val caller = Instance(group.store, modules[2], importShared(2, group.instances))
        val first = group.start(guest, "wait32", listOf(Value.I64(-1)))
        val second = group.start(caller, "forward", listOf(Value.I64(-1)))
        val timed = group.start(guest, "wait32", listOf(Value.I64(1000)))
        val cancelled = group.start(guest, "wait64", listOf(Value.I64(-4)))
        assertEquals(ThreadProgress.Timer(1000), group.run())
        assertTrue(group.cancel(cancelled))
        assertFalse(group.cancel(cancelled))
        clock.time += 200
        val grown = group.start(owner, "grow")
        val notified = group.start(owner, "notify", listOf(Value.I32(1)))
        assertEquals(ThreadProgress.Ready, group.run(2))
        assertEquals(954L, group.store.fuel)

        // One runnable thread, two sleepers and two uncollected results.
        val bytes = ThreadSnapshot.capture(group, limits)
        val input = incoming ?: bytes
        assertContentEquals(bytes, input)
        assertFailsWith<SnapshotStateException> {
            ThreadSnapshot.capture(group, limits.copy(maxTotalMemoryBytes = 131_071))
        }
        assertFailsWith<SnapshotFormatException> {
            ThreadSnapshot.restore(input, modules, config, maxThreads = 7, link = ::importShared)
        }
        val fresh = MemoryInstance(MemoryType(Limits(1u, 4u, shared = true)))
        fresh.storeI32(16, 55)
        assertFailsWith<SnapshotStateException> {
            ThreadSnapshot.restore(input, modules, config) { index, members ->
                if (index == 1) ResolvedImports(memories = listOf(fresh)) else importShared(index, members)
            }
        }
        assertEquals(55, fresh.loadI32(16))

        suspend fun finish(target: GuestThreads, now: TestClock) {
            val root = target.instances.first()
            assertSame(root.memories.single(), target.instances[1].memories.single())
            assertEquals(listOf(Value.I32(1)), target.takeResult(grown))
            assertEquals(listOf(Value.I32(1)), target.takeResult(notified))
            assertNull(target.takeResult(notified))
            assertEquals(ThreadProgress.Timer(800), target.run())
            assertEquals(listOf(Value.I32(0), Value.I32(0), Value.I32(2)), target.takeResult(first))
            assertNull(target.takeResult(second))
            now.time += 799
            val wake = target.start(root, "notify", listOf(Value.I32(1)))
            assertEquals(ThreadProgress.Ready, target.run(1))
            now.time++
            assertEquals(ThreadProgress.Complete, target.run())
            assertEquals(listOf(Value.I32(1)), target.takeResult(wake))
            assertEquals(
                listOf(77, 0, 1, 2, 123).map { Value.I32(it) },
                target.takeResult(second),
            )
            assertEquals(listOf(Value.I32(2), Value.I32(2), Value.I32(2)), target.takeResult(timed))
            val empty = target.start(root, "notify", listOf(Value.I32(-1)))
            assertEquals(ThreadProgress.Complete, target.run())
            assertEquals(listOf(Value.I32(0)), target.takeResult(empty))
            assertEquals(931L, target.store.fuel)
            assertEquals(4, root.memories.single().loadI32(16))
            assertEquals(3, root.memories.single().loadI32(20))
        }
        val receiverClock = TestClock(100_000)
        val receiver = ThreadSnapshot.restore(input, modules, config, receiverClock, limits, link = ::importShared)
        try {
            assertContentEquals(input, ThreadSnapshot.capture(receiver, limits))
            finish(receiver, receiverClock)
            finish(group, clock)
        } finally {
            receiver.store.cancel()
        }
        if (incoming != null) println("kwasm threads snapshot: restored external bytes")
        return bytes
    } finally {
        group.store.cancel()
    }
}

class ThreadTransferTest {
    @Test
    fun oneBoxLivesInTwoModulesAtDifferentTypeIndices(): Unit = runBlocking {
        verifyThreadTransfer(null)
    }

    @Test
    fun waitsAreCheckedEvenWhenTheEnvelopeChecksumMatches(): Unit = runBlocking {
        val modules = listOf(threaded(memoryOwner), threaded(memoryWorker))
        val group = GuestThreads(clock = TestClock(0))
        try {
            Instance(group.store, modules.first(), ResolvedImports())
            val worker = Instance(group.store, modules.last(), importShared(1, group.instances))
            group.start(worker, "wait64", listOf(Value.I64(1_000)))
            assertEquals(ThreadProgress.Timer(1_000), group.run())
            val bytes = ThreadSnapshot.capture(group)
            val payload = bytes.copyOf(bytes.size - 32)
            val input = CheckpointReader(payload)
            repeat(2) { input.int() } // magic and version
            var offset = 12 + input.blob().size
            repeat(6) { input.int() } // policy, next id, fuel, countdown
            offset += 24
            repeat(modules.size) { offset += 4 + input.blob().size }
            assertEquals(1, input.int())
            repeat(3) { input.int() } // id, owner and entry
            assertEquals(ThreadPhase.Waiting.ordinal, input.int())
            assertEquals(group.quantum, input.int())
            assertEquals(0, input.int())
            assertEquals(8L, input.long())
            assertEquals(1_000L, input.long())
            val address = offset + 28
            bytes[address] = 4
            assertFailsWith<SnapshotFormatException> {
                ThreadSnapshot.restore(bytes, modules, link = ::importShared)
            }
            fun tamper(at: Int, value: Long) {
                val changed = payload.copyOf()
                repeat(8) { changed[at + it] = (value ushr (8 * it)).toByte() }
                assertFailsWith<SnapshotStateException> {
                    ThreadSnapshot.restore(changed + sha256(changed), modules, link = ::importShared)
                }
            }
            tamper(address, 4)
            tamper(address, 65_536)
            tamper(address + 8, 0)
            tamper(address + 8, -2)
        } finally {
            group.store.cancel()
        }
    }

    @Test
    fun deadlineWinsTheTieAndAnInfiniteWaitIsNotATimer(): Unit = runBlocking {
        val clock = TestClock(0)
        val source = GuestThreads(clock = clock)
        try {
            val owner = Instance(source.store, threaded(memoryOwner), ResolvedImports())
            val worker = Instance(source.store, threaded(memoryWorker), importShared(1, source.instances))
            val timed = source.start(worker, "wait32", listOf(Value.I64(100)))
            val forever = source.start(worker, "wait64", listOf(Value.I64(-1)))
            assertEquals(ThreadProgress.Timer(100), source.run())
            val notify = source.start(owner, "notify", listOf(Value.I32(0)))
            clock.time = 100
            assertEquals(ThreadProgress.Deadlocked, source.run())
            assertEquals(Value.I32(2), source.takeResult(timed)?.first())
            assertEquals(Value.I32(0), source.takeResult(notify)?.single())
            assertTrue(source.cancel(forever))
            assertEquals(ThreadProgress.Complete, source.progress())
        } finally {
            source.store.cancel()
        }
    }
}
