package io.heapy.kwasm.tck

import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.component.captureSnapshot
import io.heapy.kwasm.component.restore
import io.heapy.kwasm.wasi.*
import io.heapy.kwasm.wasi.components.WasiComponents
import kotlinx.coroutines.*
import kotlin.test.*

private class TransferClock(var now: ULong = 0uL) : WasiClock {
    override fun resolutionNanos(clockId: Int): ULong = 1uL
    override fun timeNanos(clockId: Int, precisionNanos: ULong): ULong = now
}

/** The key identifies a durable prefix. The receiver refuses a stale or unrelated sink. */
private class TransferOutput(private val parked: CompletableDeferred<Unit>?) : WasiOutput, WasiSnapshotResourceHooks {
    val writes = mutableListOf<String>()
    override suspend fun write(bytes: ByteArray): Int {
        if (parked != null && writes.isNotEmpty()) {
            parked.complete(Unit)
            awaitCancellation()
        }
        val count = if (parked != null) 5 else bytes.size
        writes.add(bytes.decodeToString(0, count))
        return count
    }

    override fun externalizeOutput(fd: Int, output: WasiOutput): ByteArray? =
        if (fd == 1 && output === this) writes.joinToString("").encodeToByteArray() else null

    override fun rehydrateOutput(fd: Int, key: ByteArray): WasiOutput? =
        if (fd == 1 && key.decodeToString() == writes.joinToString("")) this else null

    override fun externalizeInput(fd: Int, input: WasiInput): ByteArray? = null
    override fun rehydrateInput(fd: Int, key: ByteArray): WasiInput? = null
    override fun externalizeDirectory(fd: Int, directory: WasiDirectory): ByteArray? = null
    override fun rehydrateDirectory(fd: Int, key: ByteArray): WasiDirectory? = null
    override fun externalizeFile(fd: Int, file: WasiFileHandle): ByteArray? = null
    override fun rehydrateFile(fd: Int, key: ByteArray): WasiFileHandle? = null
}

internal suspend fun verifyComponentTransfers(
    input: (String) -> ByteArray?,
    output: (String, ByteArray) -> Unit,
) = coroutineScope {
    val component = Component.decode(portableComponent())
    val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 5000)
    for (name in listOf("timer.bin", "write.bin")) {
        val timer = name == "timer.bin"
        val parked = CompletableDeferred<Unit>()
        val clock = TransferClock(70uL)
        val sink = if (timer) null else TransferOutput(parked)
        val originalHost = WasiComponents(
            WasiConfig(clock = clock, standardOutput = sink ?: BufferWasiOutput()),
            sleep = { nanos ->
                assertEquals(1000uL, nanos)
                parked.complete(Unit)
                awaitCancellation()
            },
        )
        val original = originalHost.linker().instantiate(component, Store(config))
        val invocation = async { original.call(if (timer) "timer" else "send") }
        val bytes = try {
            parked.await()
            clock.now += 137uL
            if (sink != null) {
                assertEquals(listOf("hello"), sink.writes)
                assertFailsWith<SnapshotStateException> { original.captureSnapshot() }
            }
            original.captureSnapshot(sink)
        } finally {
            invocation.cancelAndJoin()
            original.close()
            original.store.cancel()
        }
        val incoming = input(name)
        val payload = incoming ?: bytes
        assertContentEquals(bytes, payload, name)
        val receiving = if (timer) null else TransferOutput(null)
        val delays = mutableListOf<ULong>()
        val target = WasiComponents(
            WasiConfig(clock = TransferClock(900_000uL), standardOutput = receiving ?: BufferWasiOutput()),
            sleep = { delays.add(it) },
        )
        if (receiving != null) {
            assertFailsWith<SnapshotStateException> {
                target.linker().restore(component, payload, config, receiving)
            }
            assertTrue(receiving.writes.isEmpty())
            receiving.writes.add("hello")
        }
        val restored = target.linker().restore(component, payload, config, receiving)
        try {
            assertContentEquals(payload, restored.captureSnapshot(receiving))
            assertEquals(if (timer) 42 else 11, restored.resume(), name)
            assertEquals(20, restored.takeValue("initial"))
            if (timer) assertEquals(listOf(863uL), delays)
            else assertEquals(listOf("hello", " world"), checkNotNull(receiving).writes)
            if (incoming != null) println("kwasm $name snapshot: restored external bytes")
            println("kwasm component transfer $name: ${bytes.size} bytes, fuel ${restored.store.fuel}")
            output(name, bytes)
        } finally {
            restored.close()
            restored.store.cancel()
        }
    }
}
