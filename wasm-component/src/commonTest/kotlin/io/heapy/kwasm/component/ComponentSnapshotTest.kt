package io.heapy.kwasm.component

import io.heapy.kwasm.*
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotLimits
import kotlinx.coroutines.*
import kotlin.test.*

class ComponentSnapshotTest {
    private val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 5000)

    private class Work : ResumableComponentFunction {
        val parked = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var starts = 0

        override fun begin(arguments: List<Any?>): ComponentOperation {
            starts++
            return operation(arguments.single() as Int, true)
        }

        override fun restore(payload: ByteArray): ComponentOperation = operation(payload.single().toInt(), false)

        private fun operation(value: Int, block: Boolean) = object : ComponentOperation {
            override fun capture() = byteArrayOf(value.toByte())
            override suspend fun resume(): Int {
                if (block) {
                    parked.complete(Unit)
                    proceed.await()
                }
                return value + 1
            }
        }
    }

    private fun linker(function: ComponentFunction) =
        ComponentLinker().defineFunction("work", "async (x:u32)->u32", function)

    @Test
    fun transferCallbackOrSuspendedCoreStackWithoutRestartingHost() = runBlocking {
        withTimeout(10000) {
            for (method in listOf("invoke", "sync")) {
                val module = Component.decode(fixture("async-host"))
                val work = Work()
                val original = linker(work).instantiate(module, Store(config))
                val running = async { original.call(method, arguments = listOf(41)) }
                work.parked.await()
                val bytes = original.captureSnapshot()
                val fuel = original.store.fuel
                val other = Work()
                val restored = linker(other).restore(module, bytes, config)
                assertEquals(fuel, restored.store.fuel)
                assertFailsWith<SnapshotStateException> { restored.call(method, arguments = listOf(1)) }
                assertContentEquals(bytes, restored.captureSnapshot())
                assertEquals(42, restored.resume(), method)
                assertEquals(0, other.starts)
                assertFailsWith<SnapshotStateException> { restored.resume() }
                work.proceed.complete(Unit)
                assertEquals(42, running.await())
                assertEquals(original.store.fuel, restored.store.fuel)
                assertEquals(1, work.starts)
                restored.close()
                original.close()
            }
        }
    }

    @Test
    fun opaqueHostContinuationIsExplicitlyRejected() = runBlocking {
        withTimeout(5000) {
            val parked = CompletableDeferred<Unit>()
            val original = linker {
                parked.complete(Unit)
                awaitCancellation()
            }.instantiate(Component.decode(fixture("async-host")), Store(config))
            val running = launch { original.call("sync", arguments = listOf(5)) }
            parked.await()
            assertFailsWith<SnapshotStateException> { original.captureSnapshot() }
            running.cancelAndJoin()
            original.close()
        }
    }

    @Test
    fun rejectCorruptionLimitsAndPartialCapture() = runBlocking {
        val module = Component.decode(fixture("threads"))
        val linker = ComponentLinker()
        val instance = linker.instantiate(module, Store(config))
        val core = instance.runtime.instances.first()
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(core) }
        val bytes = instance.captureSnapshot()
        val damaged = bytes.copyOf()
        damaged[20]++
        assertFailsWith<SnapshotFormatException> { linker.restore(module, damaged, config) }
        assertFailsWith<SnapshotException> { linker.restore(Component.decode(fixture("maps")), bytes, config) }
        assertFailsWith<SnapshotException> { linker.restore(module, bytes, config, limits = SnapshotLimits(maxTables = 0)) }
        assertFailsWith<SnapshotException> { instance.captureSnapshot(limits = SnapshotLimits(maxTableElements = 1)) }
        val restored = linker.restore(module, bytes, config)
        assertEquals(42, restored.call("run", arguments = listOf(0)))
        restored.close()
        instance.close()
    }

    @Test
    fun rejectChangedPatchAndDoNotRunStartOnRestore() = runBlocking {
        val module = Component.decode(fixture("link"))
        var starts = 0
        fun host(patch: Int) = ComponentLinker().apply {
            defineFunction("tick", "()->_") {
                starts++
                Unit
            }
            defineInterface("wasi:cli/environment@0.2.$patch") { function("get-arguments", "()->list(string)") { emptyList<String>() } }
            allowPatch("wasi:cli/environment@0.2.4", "wasi:cli/environment@0.2.$patch")
            defineInterface("wasi:cli/environment@0.3.0") { function("get-arguments", "()->list(string)") { emptyList<String>() } }
        }
        val original = host(10).instantiate(module, Store(config))
        val bytes = original.captureSnapshot()
        assertFailsWith<SnapshotStateException> { host(11).restore(module, bytes, config) }
        val restored = host(10).restore(module, bytes, config)
        assertEquals(1, starts)
        restored.close()
        original.close()
    }
}
