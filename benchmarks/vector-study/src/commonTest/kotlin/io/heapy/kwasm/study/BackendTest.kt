package io.heapy.kwasm.study

import io.heapy.kwasm.CheckpointMode
import io.heapy.kwasm.ExecutionTrap
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.FunctionProfile
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Linker
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.PauseHandle
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorPoll
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class BackendTest {
    private val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 10_000,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    private val modes = listOf("scalar") + platformBackends()
    private val bytes = ByteArray(160) { p -> (p * p * 37 + p * 7 - 95).toByte() }
    private fun args(start: Int = 0, end: Int = 96) = listOf(Value.I32(start), Value.I32(end))
    private fun program(op: String = "add"): Module = Module.decode(WatComposer.compose("""
        (module
          (memory 1)
          (func (export "mix") (param i32 i32) (result v128 i32)
            v128.const i64x2 33 -9223372036854775808
            (loop
              local.get 0 local.get 0 v128.load offset=1
              local.get 0 v128.load offset=2 i32x4.$op v128.store offset=3
              local.get 0 i32.const 16 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
            local.get 0))
    """.trimIndent()))

    private fun guest(module: Module, compiler: VectorCompiler?, cfg: StoreConfig = config): Instance {
        val store = Store(cfg)
        if (compiler != null) store.installVectorCompiler(compiler)
        return Instance.instantiate(store, module).also { it.memories.single().store(0, bytes) }
    }

    private fun implementation(name: String): CachedBackend<*, *> =
        if (name in loopModes()) loopBackend(name) else backend(name)

    private fun compiled(module: Module, backend: CachedBackend<*, *>, cfg: StoreConfig = config): Instance {
        val store = Store(cfg)
        store.enableProfiling()
        backend.install(store)
        return Instance.instantiate(store, module).also { it.memories.single().store(0, bytes) }
    }

    private fun Instance.output() = memories.single().load(0, bytes.size)

    @Test
    fun signedBitsOverlappingRangesReusedCodeAndFaultsMatchTheInterpreter() = runBlocking {
        for (name in modes + loopModes()) implementation(name).use { compiler ->
            for ((index, op) in listOf("add", "sub", "mul").withIndex()) {
                val module = program(op)
                repeat(2) { n ->
                    val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
                    val fast = compiled(module, compiler)
                    try {
                        for (p in 0..15) {
                            val input = args(p)
                            assertEquals(slow.invoke("mix", input), fast.invoke("mix", input), name)
                            assertContentEquals(slow.output(), fast.output(), name)
                            assertEquals(slow.store.fuel, fast.store.fuel, name)
                        }
                        if (compiler is LoopBackend) assertEquals(16L, fast.store.executionProfile()?.loops, name)
                        assertEquals(index + 1, compiler.compiled, name)
                        assertEquals(index + n, compiler.hits, name)
                        for (p in listOf(-1, 65520, 65519, 65518)) {
                            val a = assertFailsWith<ExecutionTrap> { slow.invoke("mix", args(p)) }
                            val b = assertFailsWith<ExecutionTrap> { fast.invoke("mix", args(p)) }
                            assertEquals(a.guestStack, b.guestStack, name)
                            assertEquals(a.kind, b.kind, name)
                            assertEquals(slow.store.fuel, fast.store.fuel, name)
                        }
                        assertEquals(4L, fast.store.registerExits, name)
                    } finally {
                        fast.store.cancel()
                        slow.store.cancel()
                    }
                }
            }
        }
    }

    @Test
    fun liveFloatAndVectorValuesSurviveTheNativeCallingConvention() = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (memory 1)
              (global i32 (i32.const 77))
              (func (export "mix") (param i32 f32 f64) (result v128 f32 i32 v128 f64)
                v128.const i64x2 -1 11
                local.get 1 global.get 0
                v128.const i64x2 33 -9223372036854775808
                local.get 2
                local.get 0 local.get 0 v128.load offset=1
                local.get 0 v128.load offset=2 i32x4.mul v128.store offset=3))
        """.trimIndent()))
        val input = listOf(Value.I32(7), Value.F32(Float.fromBits(0x7fc0_1234)), Value.F64(-0.0))
        val cfg = config.copy(canonicalizeNaNs = false)
        val stepped = guest(module, null, cfg.copy(instructionCosts = InstructionCostTable { 1L }))
        try {
            val result = stepped.invoke("mix", input)
            for (name in modes) backend(name).use { compiler ->
                val fast = guest(module, compiler, cfg)
                try {
                    val actual = fast.invoke("mix", input)
                    assertEquals(result, actual, name)
                    assertEquals(0x7fc0_1234, (actual[1] as Value.F32).v.toRawBits(), name)
                    assertEquals(Long.MIN_VALUE, (actual[4] as Value.F64).v.toRawBits(), name)
                    assertContentEquals(stepped.output(), fast.output(), name)
                    assertEquals(stepped.store.fuel, fast.store.fuel, name)
                    assertEquals(1, compiler.compiled, name)
                    assertEquals(1L, fast.store.registerEntries, name)
                    assertEquals(0L, fast.store.registerExits, name)
                } finally {
                    fast.store.cancel()
                }
            }
        } finally {
            stepped.store.cancel()
        }
    }

    @Test
    fun allFuelPrefixesProduceTheSamePortableBytesAndRestoreWithoutCode() = runBlocking {
        withTimeout(120_000) {
            val module = program()
            for (name in modes + loopModes()) implementation(name).use { compiler ->
                verifyFuelPrefixes(module, compiler)
                assertTrue(compiler.compiled > 0 && compiler.hits > 0, name)
            }
        }
    }

    private suspend fun verifyFuelPrefixes(module: Module, compiler: CachedBackend<*, *>) = coroutineScope {
        val name = compiler.name
        val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
        val expected = slow.invoke("mix", args())
        val cost = config.initialFuel - slow.store.fuel
        val output = slow.output()
        val globals = slow.globals.map { it.value }
        slow.store.cancel()
        var exits = 0L
        var entries = 0L
        for (balance in 0L until cost) {
            val cfg = config.copy(initialFuel = balance)
            val stepped = guest(module, null, cfg.copy(instructionCosts = InstructionCostTable { 1L }))
            val stock = guest(module, null, cfg)
            val fast = compiled(module, compiler, cfg)
            val guests = listOf(stepped, stock, fast)
            val calls = guests.map { g -> async(start = CoroutineStart.UNDISPATCHED) { g.invoke("mix", args()) } }
            val target = Store(cfg)
            try {
                for (g in guests) g.store.awaitSnapshotCapturable()
                val context = "$name fuel=$balance"
                compareGuestState(stepped, fast, context)
                val image = KwasmSnapshot.capture(fast)
                assertContentEquals(KwasmSnapshot.capture(stock), image, context)
                val profile = checkNotNull(fast.store.executionProfile())
                exits += profile.interpreterExits
                entries += if (compiler is LoopBackend) profile.loops else profile.operations
                val restored = KwasmSnapshot.restore(image, module, target)
                assertEquals(0, target.codeCacheStats().registerPrograms)
                for (g in guests + restored) g.store.addFuel(cost - balance)
                for (call in calls) assertEquals(expected, call.await(), context)
                assertEquals(expected, restored.resume(), context)
                for (g in guests + restored) {
                    assertContentEquals(output, g.output(), context)
                    assertEquals(globals, g.globals.map { it.value }, context)
                    assertEquals(0L, g.store.fuel, context)
                }
            } finally {
                for (g in guests) g.store.cancel()
                target.cancel()
            }
        }
        assertTrue(entries > 0 && exits > 0, name)
    }

    // Custom costs have no portable encoding and use a different checkpoint countdown.
    private fun compareGuestState(stepped: Instance, fast: Instance, context: String) {
        val source = stepped.store.captureSnapshotState(stepped)
        val actual = fast.store.captureSnapshotState(fast)
        assertEquals(0L, source.fuel, context)
        assertEquals(source.fuel, actual.fuel, context)
        assertEquals(source.valueStack(), actual.valueStack(), context)
        assertEquals(source.instance.globals(), actual.instance.globals(), context)
        assertContentEquals(source.instance.memories.single().bytes(), actual.instance.memories.single().bytes(), context)
        val expected = source.frames.single()
        val frame = actual.frames.single()
        assertEquals(expected.functionIndex, frame.functionIndex, context)
        assertEquals(expected.locals(), frame.locals(), context)
        assertEquals(expected.controls.map { it.bodyPath to it.pc }, frame.controls.map { it.bodyPath to it.pc }, context)
    }

    @Test
    fun copyAndFillPreserveForwardOverlapAndPartialFaultsUnlikeBulkMemory() = runBlocking {
        for (copy in listOf(true, false)) {
            val value = if (copy) "local.get 0 v128.load" else "v128.const i32x4 0x5a5a5a5a 0x5a5a5a5a 0x5a5a5a5a 0x5a5a5a5a"
            val bulk = if (copy) "local.get 0 i32.const 32 memory.copy" else "i32.const 90 i32.const 32 memory.fill"
            val module = Module.decode(WatComposer.compose("""
                (module
                  (memory 1)
                  (global (mut i32) (i32.const 0))
                  (func (export "mix") (param i32 i32) (result i32)
                    local.get 0 global.set 0
                    (loop
                      local.get 0 $value v128.store offset=3
                      local.get 0 i32.const 16 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
                    local.get 0 global.set 0 global.get 0)
                  (func (export "bulk") (param i32)
                    local.get 0 i32.const 3 i32.add $bulk))
            """.trimIndent()))
            val loops = loopModes().filter { it.startsWith("loop-") }
            withTimeout(120_000) {
                for (name in loops) loopBackend(name).use { verifyFuelPrefixes(module, it) }
            }
            checkUnmetered(module, loops)
            val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val fast = guest(module, null)
            val builtin = guest(module, null)
            fast.store.enableProfiling()
            fast.store.installVectorLoops()
            try {
                assertEquals(slow.invoke("mix", args(1, 33)), fast.invoke("mix", args(1, 33)))
                assertContentEquals(slow.output(), fast.output())
                assertEquals(slow.store.fuel, fast.store.fuel)
                assertEquals(1L, fast.store.executionProfile()?.loops)
                assertEquals(if (copy) 64L else 32L, fast.store.executionProfile()?.vectorBytes)
                builtin.invoke("bulk", listOf(Value.I32(1)))
                assertEquals(!copy, builtin.output().contentEquals(fast.output()))
                val end = 65504L
                val initial = bytes.copyOf(32)
                for (g in listOf(slow, fast, builtin)) g.memories.single().store(end, initial)
                val a = assertFailsWith<ExecutionTrap> { slow.invoke("mix", args(65504, 65536)) }
                val b = assertFailsWith<ExecutionTrap> { fast.invoke("mix", args(65504, 65536)) }
                val c = assertFailsWith<ExecutionTrap> { builtin.invoke("bulk", listOf(Value.I32(65504))) }
                assertEquals(a.kind, b.kind)
                assertEquals(a.kind, c.kind)
                assertEquals(a.guestStack, b.guestStack)
                assertEquals(slow.store.fuel, fast.store.fuel)
                assertEquals(slow.globals.single().value, fast.globals.single().value)
                val partial = fast.memories.single().load(end, 32)
                assertFalse(partial.contentEquals(initial))
                assertContentEquals(slow.memories.single().load(end, 32), partial)
                assertContentEquals(initial, builtin.memories.single().load(end, 32))
                assertEquals(1L, fast.store.executionProfile()?.loops)
            } finally {
                for (g in listOf(slow, fast, builtin)) g.store.cancel()
            }
        }
    }

    @Test
    fun consecutiveFillAndCopyKeepRawNaNsSignedZeroAndTheLiveStackPrefix() = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module (memory 1)
              (func (export "mix") (param i32 i32 f32 f64) (result f32 v128 f64 i32)
                local.get 2 v128.const i64x2 37 -1 local.get 3
                (loop
                  local.get 0 v128.const i32x4 0x7fc01234 0x80000000 0xdeadbeef 0x7fa00005
                  v128.store offset=1
                  local.get 0 i32.const 16 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
                i32.const 0 local.set 0
                (loop
                  local.get 0 local.get 0 v128.load offset=1 v128.store offset=80
                  local.get 0 i32.const 16 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)
                local.get 0))
        """.trimIndent()))
        val input = args(0, 53) + listOf(Value.F32(Float.fromBits(0x7fc0_1234)), Value.F64(-0.0))
        // A live scalar float intentionally excludes register plans in the canonical profile.
        val raw = config.copy(canonicalizeNaNs = false)
        val slow = guest(module, null, raw.copy(instructionCosts = InstructionCostTable { 1L }))
        val fast = guest(module, null, raw)
        val canonical = guest(module, null)
        fast.store.enableProfiling()
        fast.store.installVectorLoops()
        canonical.store.enableProfiling()
        canonical.store.installVectorLoops()
        try {
            val result = fast.invoke("mix", input)
            assertEquals(slow.invoke("mix", input), result)
            assertEquals(result, canonical.invoke("mix", input))
            assertEquals(0L, canonical.store.executionProfile()?.loops)
            assertEquals(0x7fc0_1234, (result.first() as Value.F32).v.toRawBits())
            assertEquals(Long.MIN_VALUE, (result[2] as Value.F64).v.toRawBits())
            assertEquals(slow.store.fuel, fast.store.fuel)
            assertContentEquals(slow.output(), fast.output())
            assertContentEquals(slow.output(), canonical.output())
            val memory = fast.memories.single()
            val lanes = listOf(0x7fc0_1234, Int.MIN_VALUE, 0xdead_beef.toInt(), 0x7fa0_0005)
            for (p in listOf(1L, 80L)) repeat(16) { i ->
                assertEquals(lanes[i % 4], memory.loadI32(p + i * 4))
            }
            val profile = checkNotNull(fast.store.executionProfile())
            assertEquals(2L, profile.loops)
            assertEquals(8L, profile.iterations)
            assertEquals(6L, profile.backedges)
            for (name in platformLoops().filter { it.startsWith("loop-") }) loopBackend(name).use { backend ->
                val g = compiled(module, backend, StoreConfig(canonicalizeNaNs = false))
                try {
                    val actual = g.invoke("mix", input)
                    assertEquals(result, actual, name)
                    assertEquals(0x7fc0_1234, (actual.first() as Value.F32).v.toRawBits())
                    assertEquals(Long.MIN_VALUE, (actual[2] as Value.F64).v.toRawBits())
                    assertContentEquals(slow.output(), g.output(), name)
                    assertEquals(2, backend.compiled, name)
                    assertEquals(2L, g.store.executionProfile()?.loops, name)
                } finally {
                    g.store.cancel()
                }
            }
        } finally {
            slow.store.cancel()
            fast.store.cancel()
            canonical.store.cancel()
        }
    }

    @Test
    fun twoInstancesOfOnePlanUseTheirOwnImportedMemoryAfterGrowth() = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module (import "env" "memory" (memory 1))
              (func (export "mix") (param i32 i32)
                (loop
                  local.get 0 local.get 0 v128.load
                  local.get 0 v128.load offset=32 i32x4.add v128.store offset=64
                  local.get 0 i32.const 16 i32.add local.tee 0 local.get 1 i32.lt_u br_if 0)))
        """.trimIndent()))
        for (name in loopModes()) loopBackend(name).use { backend ->
            val store = Store()
            store.enableProfiling()
            backend.install(store)
            try {
                val guests = List(2) {
                    val memory = MemoryInstance(MemoryType(Limits(1u, null)))
                    Linker().defineMemory("env", "memory", memory).instantiate(module, store)
                }
                for ((i, guest) in guests.withIndex()) {
                    val memory = guest.memories.single()
                    memory.storeI32(0, 31 + i)
                    guest.invoke("mix", args(0, 32))
                    assertEquals(1L, memory.grow(1))
                    memory.storeI32(65536, 57 + i)
                    guest.invoke("mix", args(65536, 65568))
                }
                for ((i, guest) in guests.withIndex()) {
                    assertEquals(31 + i, guest.memories.single().loadI32(64))
                    assertEquals(57 + i, guest.memories.single().loadI32(65600))
                }
                assertEquals(1, backend.compiled)
                assertEquals(4L, store.executionProfile()?.loops)
                assertEquals(FunctionProfile(4, 4), store.functionProfile(module, 0))
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun unmeteredLoopsUseTheCurrentMemoryAndCountTakenEdges() = runBlocking {
        for (op in listOf("add", "sub", "mul")) checkUnmetered(program(op))
    }

    private suspend fun checkUnmetered(module: Module, implementations: List<String> = loopModes()) {
        for (mode in CheckpointMode.entries) for (name in implementations) loopBackend(name).use { backend ->
            val g = compiled(module, backend, StoreConfig(checkpointMode = mode))
            val reference = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val pins = Pins()
            backend.pins = pins
            try {
                for ((start, bound) in listOf(1 to 0, 3 to 4, 17 to 66, 0 to 96)) {
                    assertEquals(reference.invoke("mix", args(start, bound)), g.invoke("mix", args(start, bound)), name)
                    assertContentEquals(reference.output(), g.output(), name)
                }
                for (instance in listOf(g, reference)) {
                    val m = instance.memories.single()
                    assertEquals(1L, m.grow(1))
                    m.store(65536, bytes)
                    instance.invoke("mix", args(65536, 65536 + 96))
                }
                assertContentEquals(reference.memories.single().load(65536, 160), g.memories.single().load(65536, 160))
                val profile = checkNotNull(g.store.executionProfile())
                assertEquals(5L, profile.loops, name)
                assertEquals(18L, profile.iterations, name)
                assertEquals(13L, profile.backedges, name)
                if (backend.interrupt() != null) {
                    assertEquals(5, pins.guest)
                    assertEquals(if (mode == CheckpointMode.Enabled) 5 else 0, pins.flag)
                    assertEquals(5, pins.foreignCalls)
                } else if (name.startsWith("pinned-") || name.startsWith("repin-")) {
                    assertEquals(if (name.startsWith("repin-")) 18 else 5, pins.guest)
                    assertEquals(0, pins.flag)
                    assertEquals(18, pins.foreignCalls)
                }
            } finally {
                g.store.cancel()
                reference.store.cancel()
            }
        }
    }

    @Test
    fun entriesAndBackedgesBelongToTheirGuestFunctionAcrossCalls() = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (func (param i32) (result i32) local.get 0 i32.const 1 i32.add)
              (func (param i32) (result i32)
                local.get 0 i32.eqz
                if (result i32) i32.const 0
                else local.get 0 local.get 0 i32.const 1 i32.sub call 1 i32.add end)
              (func (export "mix") (param i32 i32) (result i32)
                (loop local.get 0 call 0 local.tee 0 local.get 1 i32.lt_u br_if 0)
                local.get 0 call 1))
        """.trimIndent()))
        for (cfg in listOf(StoreConfig(), config, config.copy(instructionCosts = InstructionCostTable { 1L }))) {
            val store = Store(cfg)
            store.enableProfiling()
            try {
                val g = Instance.instantiate(store, module)
                repeat(2) { assertEquals(listOf(Value.I32(10)), g.invoke("mix", args(0, 4))) }
                assertEquals(FunctionProfile(8, 0), store.functionProfile(module, 0))
                assertEquals(FunctionProfile(10, 0), store.functionProfile(module, 1))
                assertEquals(FunctionProfile(2, 6), store.functionProfile(module, 2))
                val profile = checkNotNull(store.executionProfile())
                assertEquals(20L, profile.functions)
                assertEquals(6L, profile.backedges)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun unmeteredSignalBeforeTheFirstStoreSurvivesInterruptReset() = runBlocking {
        withTimeout(30_000) {
            val module = program()
            val reference = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val result = reference.invoke("mix", args())
            for (name in loopModes()) loopBackend(name).use { backend ->
                for (cancel in listOf(false, true)) {
                    val store = Store()
                    var calls = 0
                    val requested = CompletableDeferred<PauseHandle>()
                    store.enableProfiling()
                    store.installVectorLoops({ spec ->
                        val loop = checkNotNull(backend.compile(spec))
                        VectorLoopKernel { buffer, start, end, poll ->
                            if (++calls == 1) {
                                if (cancel) store.cancel() else requested.complete(store.requestPause())
                            }
                            loop.run(buffer, start, end, poll)
                        }
                    }, interrupt = backend.interrupt())
                    val g = Instance.instantiate(store, module)
                    g.memories.single().store(0, bytes)
                    try {
                        val call = async(start = CoroutineStart.UNDISPATCHED) { g.invoke("mix", args()) }
                        if (cancel) {
                            assertFailsWith<CancellationException> { call.await() }
                            assertEquals(1L, store.executionProfile()?.iterations, name)
                        } else {
                            val pause = requested.await()
                            pause.awaitPaused()
                            store.awaitSnapshotCapturable()
                            assertEquals(1L, store.executionProfile()?.iterations, name)
                            pause.resume()
                            assertEquals(result, call.await(), name)
                            assertContentEquals(reference.output(), g.output(), name)
                            assertEquals(6L, store.executionProfile()?.iterations, name)
                            assertEquals(2, calls, name)
                        }
                    } finally {
                        store.cancel()
                    }
                }
            }
            reference.store.cancel()
        }
    }

    @Test
    fun everyTakenEdgeCanPauseRestoreOrCancelWithoutReplayingTheStore() = runBlocking {
        withTimeout(120_000) {
            val module = program()
            val expected = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val result = expected.invoke("mix", args())
            for (name in loopModes()) loopBackend(name).use { backend ->
                for (edge in 1..5) for (cancel in listOf(false, true)) {
                    val store = Store(config)
                    var edges = 0
                    lateinit var pause: PauseHandle
                    store.enableProfiling()
                    store.installVectorLoops({ spec ->
                        val loop = checkNotNull(backend.compile(spec))
                        VectorLoopKernel { buffer, start, end, poll ->
                            loop.run(buffer, start, end, VectorPoll {
                                if (++edges == edge) {
                                    if (cancel) store.cancel() else pause = store.requestPause()
                                }
                                checkNotNull(poll).advance()
                            })
                        }
                    })
                    val g = Instance.instantiate(store, module)
                    g.memories.single().store(0, bytes)
                    val target = Store(config)
                    try {
                        val execution = async(start = CoroutineStart.UNDISPATCHED) { g.invoke("mix", args()) }
                        if (cancel) {
                            assertFailsWith<CancellationException> { execution.await() }
                            assertEquals(edge, edges, name)
                            assertEquals(edge.toLong(), store.executionProfile()?.iterations)
                            continue
                        }
                        store.awaitSnapshotCapturable()
                        pause.awaitPaused()
                        assertEquals(edge.toLong(), store.executionProfile()?.backedges, name)
                        assertEquals(edge.toLong(), store.executionProfile()?.iterations, name)
                        val image = KwasmSnapshot.capture(g)
                        backend.install(target)
                        val restored = KwasmSnapshot.restore(image, module, target)
                        pause.resume()
                        assertEquals(result, execution.await(), name)
                        assertEquals(result, restored.resume(), name)
                        for (instance in listOf(g, restored)) {
                            assertEquals(expected.store.fuel, instance.store.fuel, name)
                            assertContentEquals(expected.output(), instance.output(), name)
                        }
                    } finally {
                        store.cancel()
                        target.cancel()
                    }
                }
            }
            expected.store.cancel()
        }
    }

    @Test
    fun pauseReentryAndCancellationAtTheFirstPollUseTheRealLeaf() = runBlocking {
        val module = program()
        for (name in modes) backend(name).use { compiler ->
            withTimeout(30_000) { pauseAndResume(name, compiler, module) }
            lateinit var cancelled: Instance
            var count = 0
            cancelled = guest(module, instrument(compiler) {
                count++
                cancelled.store.cancel()
            })
            assertFailsWith<CancellationException> { cancelled.invoke("mix", args()) }
            assertEquals(1, count, name)
        }
    }

    private fun instrument(backend: Backend, after: () -> Unit) = VectorCompiler { spec ->
        val kernel = checkNotNull(backend.compile(spec))
        VectorKernel { buffer, p ->
            kernel.run(buffer, p)
            after()
        }
    }

    private suspend fun pauseAndResume(name: String, compiler: Backend, module: Module) = coroutineScope {
        lateinit var pause: PauseHandle
        lateinit var source: Instance
        var count = 0
        source = guest(module, instrument(compiler) {
            if (++count == 2) pause = source.store.requestPause()
        })
        val result = async(start = CoroutineStart.UNDISPATCHED) { source.invoke("mix", args()) }
        val target = Store(config)
        var resumed = 0
        try {
            assertFalse(result.isCompleted, name)
            source.store.awaitSnapshotCapturable()
            pause.awaitPaused()
            val image = KwasmSnapshot.capture(source)
            target.installVectorCompiler(instrument(compiler) { resumed++ })
            val copy = KwasmSnapshot.restore(image, module, target)
            pause.resume()
            assertEquals(result.await(), copy.resume(), name)
            assertContentEquals(source.output(), copy.output())
            assertEquals(source.store.fuel, target.fuel)
            assertEquals(6, count, name)
            assertEquals(4, resumed, name)
        } finally {
            source.store.cancel()
            target.cancel()
        }
    }

    @Test
    fun importedGrowthRebindsTheBufferBeforeTheNextInvocation() = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "test" "grow" (func))
              (memory 1)
              (func (param i32)
                local.get 0 local.get 0 v128.load
                local.get 0 v128.load offset=16 i32x4.add v128.store offset=32)
              (func (export "drive")
                i32.const 0 call 1 call 0 i32.const 65536 call 1))
        """.trimIndent()))
        for (name in modes) backend(name).use { compiler ->
            lateinit var g: Instance
            val linker = Linker()
            linker.defineFunction("test", "grow", FuncType(emptyList(), emptyList())) {
                val mem = g.memories.single()
                assertEquals(1L, mem.grow(1))
                mem.storeI32(65536, 98)
                mem.storeI32(65552, 23)
                emptyList()
            }
            val store = Store(config)
            var runs = 0
            store.installVectorCompiler(instrument(compiler) { runs++ })
            try {
                g = linker.instantiate(module, store)
                g.memories.single().storeI32(0, 7)
                g.invoke("drive")
                assertEquals(7, g.memories.single().loadI32(32))
                assertEquals(121, g.memories.single().loadI32(65568))
                assertEquals(2, runs, name)
            } finally {
                store.cancel()
            }
        }
    }
}
