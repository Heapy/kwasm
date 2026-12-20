package io.heapy.kwasm.study

import io.heapy.kwasm.ExecutionTrap
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Linker
import io.heapy.kwasm.PauseHandle
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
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

    private fun Instance.output() = memories.single().load(0, bytes.size)

    @Test
    fun signedBitsOverlappingRangesReusedCodeAndFaultsMatchTheInterpreter() = runBlocking {
        for (name in modes) backend(name).use { compiler ->
            for ((index, op) in listOf("add", "sub", "mul").withIndex()) {
                val module = program(op)
                repeat(2) { n ->
                    val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
                    val fast = guest(module, compiler)
                    try {
                        for (p in 0..15) {
                            val input = args(p)
                            assertEquals(slow.invoke("mix", input), fast.invoke("mix", input), name)
                            assertContentEquals(slow.output(), fast.output(), name)
                            assertEquals(slow.store.fuel, fast.store.fuel, name)
                        }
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
            val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val expected = slow.invoke("mix", args())
            val cost = config.initialFuel - slow.store.fuel
            val output = slow.output()
            slow.store.cancel()
            for (name in modes) backend(name).use { compiler ->
                var exits = 0L
                for (balance in 0L until cost) {
                    val cfg = config.copy(initialFuel = balance)
                    val stock = guest(module, null, cfg)
                    val fast = guest(module, compiler, cfg)
                    val first = async(start = CoroutineStart.UNDISPATCHED) { stock.invoke("mix", args()) }
                    val second = async(start = CoroutineStart.UNDISPATCHED) { fast.invoke("mix", args()) }
                    val target = Store(cfg)
                    try {
                        stock.store.awaitSnapshotCapturable()
                        fast.store.awaitSnapshotCapturable()
                        val image = KwasmSnapshot.capture(fast)
                        assertContentEquals(KwasmSnapshot.capture(stock), image, "$name fuel=$balance")
                        exits += fast.store.registerExits
                        val restored = KwasmSnapshot.restore(image, module, target)
                        assertEquals(0, target.codeCacheStats().registerPrograms)
                        for (s in listOf(target, stock.store, fast.store)) s.addFuel(cost - balance)
                        assertEquals(expected, first.await())
                        assertEquals(expected, second.await())
                        assertEquals(expected, restored.resume())
                        for (g in listOf(stock, fast, restored)) {
                            assertContentEquals(output, g.output())
                            assertEquals(0L, g.store.fuel)
                        }
                    } finally {
                        stock.store.cancel()
                        fast.store.cancel()
                        target.cancel()
                    }
                }
                assertTrue(compiler.compiled > 0 && compiler.hits > 0 && exits > 0, name)
            }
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
