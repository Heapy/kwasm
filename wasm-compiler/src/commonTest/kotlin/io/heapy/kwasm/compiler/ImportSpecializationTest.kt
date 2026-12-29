package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Bindings
import io.heapy.kwasm.fixtures.bindingBytes
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.test.*
import kotlinx.coroutines.*

class ImportSpecializationTest {
    private val module = Module.decode(bindingBytes)

    private fun instance(store: Store, binding: FunctionBinding) =
        Instance.instantiate(store, module, ResolvedImports(functions = listOf(binding)))

    @Test
    fun onlyAnExplicitImmutableBindingCanSkipHostDispatch(): Unit = runBlocking {
        val store = Store(settings)
        check(Bindings.install(store, module))
        var calls = 0
        val opaque = instance(store, HostImport(module.functionType(0), HostFunction {
            yield()
            i32(++calls)
        }))
        val a = instance(store, HostImport.constantI32(3))
        val b = instance(store, HostImport.constantI32(-4))
        assertEquals(i32(18), a.invoke("test", i32(6)))
        assertEquals(i32(-16), b.invoke("test", i32(4)))
        assertEquals(2L, store.compiledStats()!!.entries)
        assertEquals(0L, store.compiledStats()!!.exits)
        assertEquals(i32(15), opaque.invoke("test", i32(5)))
        assertEquals(5, calls)
        assertEquals(5L, store.compiledStats()!!.exits)
        assertEquals(i32(15), a.invoke("test", i32(5)))
        assertEquals(5, calls)
        store.cancel()

        val bounded = Store(settings.copy(limits = ExecutionLimits(maxGcHeapBytes = 1_000)))
        check(Bindings.install(bounded, module))
        assertEquals(i32(12), instance(bounded, HostImport.constantI32(3)).invoke("test", i32(4)))
        assertEquals(4L, bounded.compiledStats()!!.exits)
        bounded.cancel()
    }

    @Test
    fun callCheckpointAndUnpaidArgumentsAgreeAtEveryPrefix(): Unit = runBlocking {
        val cost = 2L + 5 * 9
        suspend fun run(fast: Boolean, prefix: Long): ByteArray = coroutineScope {
            val store = Store(settings.copy(initialFuel = prefix, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend))
            try {
                if (fast) check(Bindings.install(store, module))
                val guest = instance(store, HostImport.constantI32(Int.MIN_VALUE))
                val pending = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("test", i32(5)) }
                val bytes = if (prefix == cost) byteArrayOf() else {
                    withTimeout(5_000) { store.awaitSnapshotCapturable() }
                    val image = KwasmSnapshot.capture(guest)
                    store.addFuel(cost - prefix)
                    image
                }
                assertEquals(i32(Int.MIN_VALUE), pending.await())
                assertEquals(0L, store.fuel)
                bytes
            } finally {
                store.cancel()
            }
        }
        for (prefix in 0L..cost) {
            assertContentEquals(run(false, prefix), run(true, prefix), "prefix=$prefix")
        }
    }
}
