package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private val turnProgram = """
    (module
      (memory 1 1 shared)
      (func (export "sum") (param i32) (result i32) (local i32)
        loop
          local.get 1 local.get 0 i32.add local.set 1
          local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
        end
        local.get 1)
      (func (export "mark") (result i32)
        i32.const 0 i32.const 42 i32.atomic.rmw.xchg))
"""

internal suspend fun checkThreadTurns(
    step: Boolean = false,
    install: ((Module, Store) -> Unit)? = null,
): Long {
    val policy = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 1_000_000,
        instructionCosts = if (step) InstructionCostTable { 1L } else null,
    )
    val group = GuestThreads(Store(policy), quantum = 64)
    val store = group.store
    val module = threaded(turnProgram)
    try {
        store.enableProfiling()
        install?.invoke(module, store)
        val root = Instance(store, module, ResolvedImports())
        val sum = group.start(root, "sum", listOf(Value.I32(4096)))
        val mark = group.start(root, "mark")
        assertFailsWith<IllegalStateException> { root.invoke("mark") }
        assertEquals(ThreadProgress.Ready, group.run(1))
        assertEquals(999936L, store.fuel)
        assertEquals(0, root.memories.single().loadI32(0))
        assertEquals(ThreadProgress.Ready, group.run(1))
        assertEquals(listOf(Value.I32(0)), group.takeResult(mark))
        assertEquals(42, root.memories.single().loadI32(0))
        assertNull(group.takeResult(sum))
        assertEquals(ThreadProgress.Complete, group.run())
        assertEquals(listOf(Value.I32(4096 * 4097 / 2)), group.takeResult(sum))
        if (install != null) {
            val stats = assertNotNull(store.compiledStats())
            assertTrue(stats.entries > 0 && stats.backedges > 0, stats.toString())
        } else if (!step) {
            val profile = assertNotNull(store.executionProfile())
            assertTrue(profile.registerEntries > 0, profile.toString())
        }
        return store.fuel
    } finally {
        store.cancel()
    }
}

class ThreadSchedulingTest {
    @Test
    fun aSpawnImportCanEnqueueButCannotReenterOrSplitTheStore(): Unit = runBlocking {
        withTimeout(15_000L) {
            val module = threaded("""
                (module
                  (import "host" "spawn" (func (param i32) (result i32)))
                  (memory 1 1 shared)
                  (func (export "parent") (result i32 i32)
                    i32.const 5 call 0
                    i32.const 0 i32.const 0 i64.const -1 memory.atomic.wait32)
                  (func (export "child") (param i32) (result i32)
                    i32.const 0 local.get 0 i32.atomic.store
                    i32.const 0 i32.const 1 memory.atomic.notify))
            """)
            val group = GuestThreads(maxThreads = 2)
            val entered = CompletableDeferred<Int>()
            val release = CompletableDeferred<Unit>()
            val spawn = HostImport(FuncType(listOf(ValType.I32), listOf(ValType.I32))) { arguments ->
                assertFailsWith<IllegalStateException> { group.run() }
                val child = group.start(group.instances.single(), "child", arguments)
                assertFailsWith<IllegalStateException> { group.start(group.instances.single(), "parent") }
                entered.complete(child)
                release.await()
                listOf(Value.I32(child))
            }
            val root = Instance(group.store, module, ResolvedImports(functions = listOf(spawn)))
            val parent = group.start(root, "parent")
            val job = async { group.run() }
            try {
                val child = entered.await()
                assertEquals(StoreStatus.InHostImport, group.store.status.value)
                assertFailsWith<SnapshotStateException> { ThreadSnapshot.capture(group) }
                assertFailsWith<IllegalStateException> { group.progress() }
                val pause = group.store.requestPause()
                release.complete(Unit)
                pause.awaitPaused()
                assertEquals(0, root.memories.single().loadI32(0))
                pause.resume()
                assertEquals(ThreadProgress.Complete, job.await())
                assertEquals(listOf(Value.I32(child), Value.I32(0)), group.takeResult(parent))
                assertEquals(listOf(Value.I32(1)), group.takeResult(child))
                assertEquals(5, root.memories.single().loadI32(0))
                group.close()
                assertEquals(listOf(Value.I32(0)), root.invoke("child", listOf(Value.I32(7))))
            } finally {
                job.cancelAndJoin()
                group.store.cancel()
            }
        }
    }

    @Test
    fun aSpinningNotifierYieldsAndEveryUnpaidCutRestoresTheSameSchedule(): Unit = runBlocking {
        withTimeout(30_000L) {
            val module = Module.decode(WatComposer.compose("""
                (module
                  (memory 8 8 shared (pagesize 1))
                  (func (export "signal") (result i32) (local i32)
                    loop
                      local.get 0 i32.const 1 i32.add local.set 0
                      i32.const 0 i32.const 1 memory.atomic.notify i32.eqz br_if 0
                    end local.get 0)
                  (func (export "sleep") (result i32 i32)
                    i32.const 4 i32.const 1 i32.atomic.rmw.add drop
                    i32.const 0 i32.const 0 i64.const -1 memory.atomic.wait32
                    i32.const 4 i32.const 1 i32.atomic.rmw.add))
            """.trimIndent()), features = ModuleFeatures(threads = true, customPageSizes = true))
            for (quantum in listOf(1, 5, 11)) {
                val config = StoreConfig(
                    canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 500,
                    fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
                )
                fun start(policy: StoreConfig): GuestThreads {
                    val group = GuestThreads(Store(policy), quantum = quantum)
                    val root = Instance(group.store, module, ResolvedImports())
                    assertEquals(1, group.start(root, "signal"))
                    assertEquals(2, group.start(root, "sleep"))
                    return group
                }
                suspend fun finish(group: GuestThreads): Pair<Long, List<Value>> {
                    try {
                        assertEquals(ThreadProgress.Complete, group.run(500))
                        assertEquals(listOf(Value.I32(0), Value.I32(1)), group.takeResult(2))
                        assertEquals(2, group.instances.single().memories.single().loadI32(4))
                        return group.store.fuel to assertNotNull(group.takeResult(1))
                    } finally {
                        group.store.cancel()
                    }
                }
                val expected = finish(start(config.copy(listener = StepInterpreter)))
                assertEquals(expected, finish(start(config)))
                assertTrue((expected.second.single() as Value.I32).v > 1)
                for (cut in 0 until config.initialFuel - expected.first) {
                    val group = start(config.copy(initialFuel = cut))
                    val job = async { group.run() }
                    try {
                        group.store.awaitSnapshotCapturable()
                        assertEquals(StoreStatus.WaitingForFuel, group.store.status.value)
                        val bytes = ThreadSnapshot.capture(group)
                        val target = ThreadSnapshot.restore(bytes, listOf(module), config)
                        target.store.addFuel(config.initialFuel - cut)
                        assertEquals(expected, finish(target), "quantum=$quantum cut=$cut")
                    } finally {
                        job.cancelAndJoin()
                        group.store.cancel()
                    }
                }
            }
        }
    }

    private fun waitModule() = threaded("""
        (module
          (memory 1 1 shared)
          (func (export "wait") (param i64) (result i32)
            i32.const 0 i32.const 0 local.get 0 memory.atomic.wait32))
    """)

    @Test
    fun schedulerClockCannotStartDuringCapture(): Unit = runBlocking {
        var inspect: (() -> Unit)? = null
        val group = GuestThreads(clock = GuestThreadClock { inspect?.invoke(); 0L })
        try {
            val root = Instance(group.store, waitModule(), ResolvedImports())
            val args = listOf(Value.I64(-1))
            val waiter = group.start(root, "wait", args)
            assertEquals(ThreadProgress.Deadlocked, group.run())
            val before = ThreadSnapshot.capture(group)
            inspect = {
                inspect = null
                assertFailsWith<IllegalStateException> { group.start(root, "wait", args) }
            }
            assertContentEquals(before, ThreadSnapshot.capture(group))
            assertNull(inspect)
            assertTrue(group.cancel(waiter))
            assertEquals(2, group.start(root, "wait", args))
        } finally {
            group.store.cancel()
        }
    }

    @Test
    fun schedulerClockCannotChangeQueuesDuringProgress(): Unit = runBlocking {
        var inspect: (() -> Unit)? = null
        val group = GuestThreads(clock = GuestThreadClock { inspect?.invoke(); 0L })
        try {
            val root = Instance(group.store, waitModule(), ResolvedImports())
            val waiter = group.start(root, "wait", listOf(Value.I64(10)))
            assertEquals(ThreadProgress.Timer(10), group.run())
            inspect = {
                inspect = null
                assertFailsWith<IllegalStateException> { group.cancel(waiter) }
                assertFailsWith<IllegalStateException> { group.progress() }
                assertFailsWith<IllegalStateException> { group.close() }
            }
            assertEquals(ThreadProgress.Timer(10), group.progress())
            assertNull(inspect)
            assertTrue(group.cancel(waiter))
            assertEquals(ThreadProgress.Complete, group.progress())
        } finally {
            group.store.cancel()
        }
    }

    @Test
    fun schedulerArgumentEvaluationCannotOverbookTheLastSlot(): Unit = runBlocking {
        val group = GuestThreads(maxThreads = 1)
        try {
            val root = Instance(group.store, waitModule(), ResolvedImports())
            var reads = 0
            val args = object : AbstractList<Value>() {
                override val size: Int get() = 1
                override fun get(index: Int): Value {
                    assertEquals(0, index)
                    reads++
                    assertFailsWith<IllegalStateException> { group.start(root, "wait", listOf(Value.I64(0))) }
                    assertFailsWith<IllegalStateException> { group.close() }
                    return Value.I64(0)
                }
            }
            assertFailsWith<LinkException> { group.start(root, "wait", listOf(Value.I32(0))) }
            val id = group.start(root, "wait", args)
            assertEquals(1, id)
            assertEquals(1, reads)
            assertEquals(ThreadProgress.Complete, group.run())
            assertEquals(listOf(Value.I32(2)), group.takeResult(id))
            assertNull(group.takeResult(2))
            val invalid = object : AbstractList<Value>() {
                override val size: Int get() = 2
                override fun get(index: Int): Value = error("wrong arity should fail before reading elements")
            }
            assertFailsWith<LinkException> { group.start(root, "wait", invalid) }
            val cancelled = object : AbstractList<Value>() {
                override val size: Int get() = 1
                override fun get(index: Int): Value {
                    group.store.cancel()
                    return Value.I64(0)
                }
            }
            assertFailsWith<IllegalStateException> { group.start(root, "wait", cancelled) }
        } finally {
            group.store.cancel()
        }
    }

    @Test
    fun virtualTimeBeyondSignedElapsedRangeExpiresOnlyFiniteWaits(): Unit = runBlocking {
        var time = Long.MIN_VALUE
        val group = GuestThreads(clock = GuestThreadClock { time })
        try {
            val root = Instance(group.store, waitModule(), ResolvedImports())
            val finite = group.start(root, "wait", listOf(Value.I64(Long.MAX_VALUE)))
            val indefinite = group.start(root, "wait", listOf(Value.I64(-1)))
            assertEquals(ThreadProgress.Timer(Long.MAX_VALUE), group.run())
            val fuel = group.store.fuel
            time = 0L
            assertEquals(ThreadProgress.Ready, group.progress())
            assertEquals(fuel, group.store.fuel)
            assertEquals(ThreadProgress.Deadlocked, group.run())
            assertEquals(listOf(Value.I32(2)), group.takeResult(finite))
            assertTrue(group.cancel(indefinite))
            assertEquals(ThreadProgress.Complete, group.progress())
        } finally {
            group.store.cancel()
        }
    }

    @Test
    fun solitaryWaitPublishesFuelAndIsCancellable(): Unit = runBlocking {
        withTimeout(15_000L) {
            val module = waitModule()
            val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 23))
            val root = Instance(store, module, ResolvedImports())
            try {
                assertEquals(listOf(Value.I32(2)), root.invoke("wait", listOf(Value.I64(1))))
                val job = async { root.invoke("wait", listOf(Value.I64(-1))) }
                store.status.first { it == StoreStatus.WaitingForAtomic }
                assertEquals(15L, store.fuel)
                store.cancel()
                job.join()
                assertTrue(job.isCancelled && store.poisoned)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun quantumCutsAnOptimizedLoopAndMatchesStepping(): Unit = runBlocking {
        assertEquals(checkThreadTurns(step = true), checkThreadTurns())
    }

    @Test
    fun aCustomPriceConsumesOneTurnSlotOnlyAfterPayment(): Unit = runBlocking {
        withTimeout(15_000L) {
            val store = Store(StoreConfig(
                fuelEnabled = true, initialFuel = 7, canonicalizeNaNs = true,
                instructionCosts = InstructionCostTable { 3L },
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ))
            val group = GuestThreads(store, quantum = 3)
            val root = Instance(store, threaded(turnProgram), ResolvedImports())
            val first = group.start(root, "mark")
            val second = group.start(root, "mark")
            val run = async { group.run(1) }
            try {
                store.awaitSnapshotCapturable()
                assertEquals(StoreStatus.WaitingForFuel, store.status.value)
                assertEquals(1L, store.fuel)
                assertEquals(0, root.memories.single().loadI32(0))
                store.withThreadCapture(group) { state ->
                    assertEquals(listOf(first, second), state.threads.map { it.id })
                    assertEquals(listOf(1, 3), state.threads.map { it.budget })
                }
                assertFailsWith<SnapshotStateException> { ThreadSnapshot.capture(group) }
                store.addFuel(11)
                assertEquals(ThreadProgress.Ready, run.await())
                assertEquals(9L, store.fuel)
                assertEquals(listOf(Value.I32(0)), group.takeResult(first))
                assertEquals(ThreadProgress.Complete, group.run(1))
                assertEquals(listOf(Value.I32(42)), group.takeResult(second))
                assertEquals(0L, store.fuel)
            } finally {
                run.cancelAndJoin()
                store.cancel()
            }
        }
    }

    @Test
    fun aStoppedTurnResumesWithTheUnspentQuantumAndDoesNotRepeatTheWrite(): Unit = runBlocking {
        withTimeout(15_000L) {
            val module = threaded("""
                (module
                  (memory 1 1 shared)
                  (func (export "work") (result i32)
                    i32.const 0 i32.const 1 i32.atomic.rmw.add drop
                    i32.const 0 i32.atomic.load i32.const 10 i32.add))
            """)
            val config = StoreConfig(
                fuelEnabled = true, initialFuel = 3, canonicalizeNaNs = true,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            )
            val source = GuestThreads(Store(config), quantum = 5)
            val root = Instance(source.store, module, ResolvedImports())
            val first = source.start(root, "work")
            val second = source.start(root, "work")
            val run = async { source.run() }
            try {
                source.store.awaitSnapshotCapturable()
                assertEquals(StoreStatus.WaitingForFuel, source.store.status.value)
                assertEquals(1, root.memories.single().loadI32(0))
                assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(root) }
                val bytes = ThreadSnapshot.capture(source)
                val target = ThreadSnapshot.restore(bytes, listOf(module), config)
                try {
                    assertContentEquals(bytes, ThreadSnapshot.capture(target))
                    target.store.addFuel(13)
                    assertEquals(ThreadProgress.Ready, target.run(1))
                    assertEquals(11L, target.store.fuel)
                    assertEquals(1, target.instances.single().memories.single().loadI32(0))
                    assertEquals(ThreadProgress.Complete, target.run())
                    assertEquals(0L, target.store.fuel)
                    assertEquals(listOf(Value.I32(12)), target.takeResult(first))
                    assertEquals(listOf(Value.I32(12)), target.takeResult(second))
                    assertEquals(2, target.instances.single().memories.single().loadI32(0))
                } finally {
                    target.store.cancel()
                }
            } finally {
                run.cancelAndJoin()
                source.store.cancel()
            }
            assertTrue(source.store.poisoned)
        }
    }

    @Test
    fun atomicWidthAlignmentAndAddressUseTheSelectedMemory(): Unit = runBlocking {
        val binary = WatComposer.compose("""
            (module
              (memory 1 1 shared)
              (memory i64 1 2 shared)
              (func (export "exchange") (result i64 i64 i32)
                i64.const 1 i64.const 511 i64.atomic.store8 1 offset=3
                i64.const 1 i64.const 511 i64.const 256 i64.atomic.rmw8.cmpxchg_u 1 offset=3
                i64.const 4 i64.atomic.load8_u 1
                i32.const 4 i32.atomic.load)
              (func (export "bad") i64.const 2 i64.const 0 i64.atomic.store 1 offset=2)
              (func (export "overflow") i64.const -1 i64.atomic.load 1 offset=1 drop)
              (func (export "aligned") (result i32)
                atomic.fence i64.const 1 i32.atomic.load 1 offset=3))
        """.trimIndent())
        assertEquals("threads", assertFailsWith<UnsupportedFeature> { Module.decode(binary) }.feature)
        val module = Module.decode(binary, features = ModuleFeatures(threads = true))
        for (mode in CorpusMode.entries) {
            val store = mode.store()
            try {
                val root = Instance(store, module, ResolvedImports())
                assertEquals(listOf(Value.I64(255), Value.I64(0), Value.I32(0)), root.invoke("exchange"))
                val unaligned = assertFailsWith<WasmTrap> { root.invoke("bad") }
                assertEquals(TrapKind.UNALIGNED_ATOMIC, unaligned.kind)
                assertEquals(2, unaligned.guestStack.first().instructionIndex)
                val overflow = assertFailsWith<WasmTrap> { root.invoke("overflow") }
                assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, overflow.kind)
                assertEquals(listOf(Value.I32(0)), root.invoke("aligned"))
            } finally {
                store.cancel()
            }
        }
    }
}
