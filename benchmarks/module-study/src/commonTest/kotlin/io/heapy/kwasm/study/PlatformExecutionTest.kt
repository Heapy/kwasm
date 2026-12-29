package io.heapy.kwasm.study

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.test.*
import kotlinx.coroutines.*

internal expect val backends: List<String>

/** Link and execute the actual generated artifacts selected by compileGuests, including each JIT. */
class PlatformExecutionTest {
    private val onDemand = setOf("jit", "jit-closed", "clang", "patch")

    @AfterTest
    fun retire() = finishPlatform(report = false)

    private fun store(module: Module, name: String, backend: String?, config: StoreConfig): Store =
        Store(config).also {
            if (backend != null) assertTrue(install(backend, name, module, it), "$name/$backend")
        }

    private data class Outcome(
        val result: List<Value>?, val trap: TrapKind?, val frames: List<GuestStackFrame>, val fuel: Long,
    )

    @Test
    fun overlapsRemaindersTrapsAndChangedMemory(): Unit = runBlocking {
        val module = Module.decode(fixtures["scalar"] ?: return@runBlocking)
        val config = StoreConfig(fuelEnabled = true, initialFuel = 2_000_000, checkpointInterval = 43)
        for (backend in backends) {
            val slow = store(module, "scalar", null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val fast = store(module, "scalar", backend, config)
            val reference = Instance.instantiate(slow, module)
            val compiled = Instance.instantiate(fast, module)
            suspend fun Instance.run(start: Int, limit: Int): Outcome {
                var trap: WasmTrap? = null
                val result = try {
                    invoke("filter", listOf(Value.I32(start), Value.I32(limit), Value.I32(-13)))
                } catch (failure: WasmTrap) { trap = failure; null }
                return Outcome(result, trap?.kind, trap?.guestStack.orEmpty(), store.fuel)
            }
            suspend fun compare(start: Int, limit: Int) {
                val label = "$backend start=$start limit=$limit"
                assertEquals(reference.run(start, limit), compiled.run(start, limit), label)
                val size = minOf(131072L, reference.memories[0].byteSize).toInt()
                assertContentEquals(reference.memories[0].load(0, size), compiled.memories[0].load(0, size), label)
            }
            try {
                for (guest in listOf(reference, compiled)) {
                    guest.memories[0].store(0L, ByteArray(65536) { (it * 199 + 47).toByte() })
                }
                compare(1, 202)
                assertTrue((fast.compiledStats()?.entries ?: 0) > 0, backend)
                compare(3, 4)
                compare(5, 15)
                compare(32764, 32768)
                compare(32765, 32766)
                compare(32641, 32768)
                compare(-1, 1)
                for (guest in listOf(reference, compiled)) assertEquals(1L, guest.memories[0].grow(1))
                compare(32765, 33001)
                for (guest in listOf(reference, compiled)) assertEquals(2L, guest.memories[0].grow(4096))
                val before = fast.compiledStats()!!.entries
                compare(32769, 33123)
                assertEquals(before, fast.compiledStats()!!.entries)
            } finally {
                fast.cancel()
                slow.cancel()
            }
        }
    }

    @Test
    fun nestedSitesUseTheirOwnKernels(): Unit = runBlocking {
        val module = Module.decode(fixtures["relocated"] ?: return@runBlocking)
        val count = HOT_AFTER + 31
        val config = StoreConfig(fuelEnabled = true, initialFuel = 50_000, checkpointInterval = 43)
        for (backend in backends) {
            val slow = store(module, "relocated", null, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val fast = store(module, "relocated", backend, config)
            try {
                val reference = Instance.instantiate(slow, module)
                val compiled = Instance.instantiate(fast, module)
                suspend fun compare(export: String, args: List<Value>, expectedEntry: Boolean) {
                    val label = "$backend/$export $args"
                    val before = fast.compiledStats()?.entries ?: 0L
                    assertEquals(reference.invoke(export, args), compiled.invoke(export, args), label)
                    assertEquals(slow.fuel, fast.fuel, label)
                    assertEquals(expectedEntry, (fast.compiledStats()?.entries ?: 0L) > before, label)
                }
                val i32Only = backend in setOf("c", "llvm", "clang", "patch")
                compare("wide", listOf(Value.I64(count.toLong())), expectedEntry = !i32Only)
                for (seed in listOf(-7, 7, -13, 13)) {
                    compare("mix", listOf(Value.I32(count), Value.I32(seed)), expectedEntry = true)
                }
            } finally {
                fast.cancel()
                slow.cancel()
            }
        }
    }

    @Test
    fun eachCompiledBackedgeCanParkAndCancel(): Unit = runBlocking {
        val module = Module.decode(fixtures["suspend"] ?: return@runBlocking)
        val count = HOT_AFTER + 4
        val args = listOf(Value.I32(count), Value.I32(-44))
        val config = StoreConfig(fuelEnabled = true, initialFuel = 1024, canonicalizeNaNs = true, checkpointInterval = 43)
        val cost = 2L + count * 15
        suspend fun capture(backend: String?, at: Int, cancel: Boolean): ByteArray? = coroutineScope {
            val threshold = if (backend in onDemand) HOT_AFTER else 0
            val remaining = config.initialFuel - 1 - at * 15
            var pause: PauseHandle? = null
            val listener = if (backend != null) null else object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    if (instructionIndex == 0 && store.fuel == remaining) pause = store.requestPause()
                }
            }
            val host = store(module, "suspend", backend, config.copy(listener = listener))
            var visited = threshold
            if (backend != null) host.observeCompiledBackedges {
                if (++visited == at) {
                    if (cancel) host.cancel() else pause = host.requestPause()
                }
            }
            try {
                val guest = Instance.instantiate(host, module)
                val run = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("park", args) }
                if (cancel) {
                    assertFailsWith<CancellationException> { run.await() }
                    assertEquals(at, visited)
                    assertTrue(host.poisoned)
                    return@coroutineScope null
                }
                assertFalse(run.isCompleted, "$backend edge=$at")
                host.awaitSnapshotCapturable()
                val handle = assertNotNull(pause)
                handle.awaitPaused()
                assertEquals(remaining, host.fuel)
                val state = host.captureSnapshotState(guest)
                assertEquals(0, state.frames.last().controls.last().pc)
                assertEquals(config.checkpointInterval, state.instructionsUntilCheckpoint)
                val image = KwasmSnapshot.capture(guest)
                if (backend != null) {
                    assertEquals(at, visited)
                    assertTrue(host.compiledStats()!!.entries > 0, backend)
                    host.observeCompiledBackedges(null)
                }
                handle.resume()
                val result = run.await()
                assertEquals(config.initialFuel - cost, host.fuel)
                val vm = Store(config)
                try {
                    assertEquals(result, KwasmSnapshot.restore(image, module, vm).resume())
                    assertEquals(host.fuel, vm.fuel)
                } finally {
                    vm.cancel()
                }
                image
            } finally {
                host.cancel()
            }
        }
        withTimeout(60_000) {
            for (at in 1 until count) {
                val expected = capture(null, at, cancel = false)
                for (backend in backends) {
                    if (at <= HOT_AFTER && backend in onDemand) continue
                    assertContentEquals(expected, capture(backend, at, cancel = false), "$backend edge=$at")
                    capture(backend, at, cancel = true)
                }
            }
        }
    }

    @Test
    fun everyFuelPrefixIncludingTheJitThreshold(): Unit = runBlocking {
        val module = Module.decode(fixtures["suspend"] ?: return@runBlocking)
        val iterations = 12
        val cost = 2L + iterations * 15
        val args = listOf(Value.I32(iterations), Value.I32(-44))
        suspend fun run(backend: String?, prefix: Long): Pair<ByteArray?, List<Value>> = coroutineScope {
            val config = StoreConfig(fuelEnabled = true, initialFuel = prefix, checkpointInterval = 31,
                canonicalizeNaNs = true, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend)
            val store = store(module, "suspend", backend, config)
            try {
                val guest = Instance.instantiate(store, module)
                val call = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("park", args) }
                val bytes = if (prefix == cost) null else {
                    assertFalse(call.isCompleted)
                    store.awaitSnapshotCapturable()
                    val image = KwasmSnapshot.capture(guest)
                    store.addFuel(cost - prefix)
                    image
                }
                val result = call.await()
                assertEquals(0L, store.fuel)
                if (backend != null && prefix == cost) assertTrue((store.compiledStats()?.entries ?: 0) > 0, backend)
                bytes to result
            } finally {
                store.cancel()
            }
        }
        for (prefix in 0L..cost) {
            val reference = run(null, prefix)
            for (backend in backends) {
                val (image, result) = run(backend, prefix)
                assertEquals(reference.second, result, "$backend fuel=$prefix")
                assertContentEquals(reference.first, image, "$backend fuel=$prefix")
            }
        }
    }
}
