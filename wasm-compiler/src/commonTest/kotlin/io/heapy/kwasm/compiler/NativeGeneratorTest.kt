package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.*

class NativeGeneratorTest {
    private fun loop(multiplier: Int, combine: String = "i32.xor"): Module = Module.decode(WatComposer.compose("""
        (module (func (export "mix") (param i32 i32) (result i32)
          (loop
            local.get 1 local.get 0 i32.add local.get 0 i32.rotl
            local.get 1 $combine i32.const $multiplier i32.mul local.set 1
            local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
          local.get 1))
    """.trimIndent()))

    private fun compile(module: Module, backend: NativeBackend) =
        KwasmCompiler(module, NativeGenerator(backend, "linuxArm64", true)).compileRegion(0, listOf(0))

    @Test
    fun onlyExactStencilShapesCanSelectTheDataRelocation() {
        for (value in listOf(1234567, -3561, Int.MIN_VALUE)) {
            val module = loop(value)
            val site = assertIs<Compilation.Emitted<NativeRegion>>(compile(module, NativeBackend.Patch)).output.patch!!
            assertEquals(0, site.stencil)
            assertEquals(value, site.multiplier)
            val c = assertIs<Compilation.Emitted<NativeRegion>>(compile(module, NativeBackend.C)).output
            val llvm = assertIs<Compilation.Emitted<NativeRegion>>(compile(module, NativeBackend.LLVM)).output
            assertTrue("__atomic_load_n" in c.source)
            assertTrue("load atomic" in llvm.source && "llvm.fshl" in llvm.source)
        }
        assertIs<Compilation.Declined>(compile(loop(9, "i32.or"), NativeBackend.Patch))
        for (target in listOf("iosArm64", "iosSimulatorArm64")) {
            for (backend in listOf(NativeBackend.Clang, NativeBackend.Patch)) {
                assertFailsWith<IllegalArgumentException> { NativeGenerator(backend, target) }
            }
        }
    }

    /** Exercise the foreign ABI on every test target, independently of the platform assembler. */
    private fun artifact(module: Module, limit: Int): CompiledModule {
        val compiler = KwasmCompiler(module, NativeGenerator(NativeBackend.C, "macosArm64", true))
        val code = assertIs<Compilation.Emitted<NativeRegion>>(compiler.compileRegion(0, listOf(0))).output
        val region = code.bind { frame, n ->
            val slots = frame.slots
            var i = slots[0].toInt()
            var value = slots[1].toInt()
            val done = minOf(n, limit)
            repeat(done) {
                value = ((value + i).rotateLeft(i) xor value) * 1234567
                i--
            }
            slots[0] = i.toLong()
            slots[1] = value.toLong()
            slots[2] = i.toLong()
            done
        }
        return CompiledModule(compiler.id, listOf(region))
    }

    @Test
    fun everyFuelPrefixMatchesWithFullShortAndRefusedBatches(): Unit = runBlocking {
        val module = loop(1234567)
        val count = 6
        val args = i32(count, -789)
        val cost = 2L + count * 15
        suspend fun run(prefix: Long, limit: Int?): ByteArray? = coroutineScope {
            val config = settings.copy(initialFuel = prefix, checkpointInterval = 37,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend)
            val store = Store(config)
            if (limit != null) {
                val artifact = artifact(module, limit)
                assertTrue(store.installCompiledModule(module, artifact, artifact.id.spec))
            }
            val guest = Instance.instantiate(store, module)
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("mix", args) }
                val image = if (prefix == cost) null else {
                    assertFalse(task.isCompleted)
                    store.awaitSnapshotCapturable()
                    val image = KwasmSnapshot.capture(guest)
                    store.addFuel(cost - prefix)
                    image
                }
                var answer = -789
                for (i in count downTo 1) answer = ((answer + i).rotateLeft(i) xor answer) * 1234567
                assertEquals(i32(answer), task.await())
                assertEquals(0L, store.fuel)
                if (prefix == cost && limit != null) {
                    val stats = store.compiledStats()!!
                    if (limit == 0) assertEquals(0L, stats.entries) else assertTrue(stats.entries > 0)
                    if (limit > count) assertEquals(count - 1L, stats.backedges)
                }
                image
            } finally {
                store.cancel()
            }
        }
        for (prefix in 0L..cost) {
            val reference = run(prefix, null)
            for (limit in listOf(0, 2, 8)) assertContentEquals(reference, run(prefix, limit), "fuel=$prefix limit=$limit")
        }
    }

    @Test
    fun explicitPauseAndCancellationSeeEachCompletedIteration(): Unit = runBlocking {
        val module = loop(1234567)
        for (cancel in listOf(false, true)) for (at in 1..5) {
            val store = Store(settings)
            var visited = 0
            lateinit var handle: PauseHandle
            val code = artifact(module, 10)
            check(store.installCompiledModule(module, code, code.id.spec))
            store.observeCompiledBackedges {
                if (++visited == at) {
                    if (cancel) store.cancel() else handle = store.requestPause()
                }
            }
            val guest = Instance.instantiate(store, module)
            val task = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("mix", i32(6, 12)) }
            if (cancel) assertFailsWith<CancellationException> { task.await() } else {
                withTimeout(5_000) { store.awaitSnapshotCapturable() }
                assertEquals(at, visited)
                handle.awaitPaused()
                assertEquals(settings.initialFuel - 1 - 15 * at, store.fuel)
                val image = KwasmSnapshot.capture(guest)
                val copy = KwasmSnapshot.restore(image, module, Store(settings))
                handle.resume()
                assertEquals(task.await(), copy.resume())
                assertEquals(store.fuel, copy.store.fuel)
                copy.store.cancel()
            }
            if (cancel) assertEquals(at, visited)
            store.cancel()
        }
    }
}
