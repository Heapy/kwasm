package io.heapy.kwasm.study

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import java.io.File
import kotlinx.coroutines.*

/** Diagnostic mode. Keep the injected pause handle outside the application code cache. */
public fun main(args: Array<String>): Unit = runBlocking {
    val module = Module.decode(File(args[0]).readBytes())
    val path = if (module.globals.isEmpty()) 0 else 3
    val iterations = 2048
    val stop = 833
    val cost = if (path == 0) 15L else 12L
    val full = path + 2 + cost * iterations
    val remaining = 1 + cost * (iterations - stop)

    suspend fun capture(jit: Boolean): ByteArray = coroutineScope {
        lateinit var handle: PauseHandle
        var edge = 0
        val listener = if (jit) null else object : ExecutionListener {
            override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                if (instructionIndex == 0 && store.fuel == remaining) handle = store.requestPause()
            }
        }
        val store = Store(StoreConfig(
            fuelEnabled = true, initialFuel = full, canonicalizeNaNs = true, listener = listener,
            fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
        ))
        if (jit) {
            check(installJit(module, store))
            store.observeCompiledBackedges { if (++edge == stop - HOT_AFTER) handle = store.requestPause() }
        }
        val guest = Instance.instantiate(store, module)
        try {
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                guest.invoke("park", listOf(Value.I32(iterations), Value.I32(42)))
            }
            check(!pending.isCompleted)
            store.awaitSnapshotCapturable()
            handle.awaitPaused()
            check(store.status.value == StoreStatus.Paused)
            check(store.fuel == remaining) { "jit=$jit edge=$edge fuel=${store.fuel} expected=$remaining" }
            check(store.captureSnapshotState(guest).frames.last().controls.last().pc == 0)
            if (jit) check(store.compiledStats()!!.backedges == (stop - HOT_AFTER - 1).toLong())
            val image = KwasmSnapshot.capture(guest)
            handle.resume()
            val result = pending.await()
            check(store.fuel == 0L)
            println("PAUSED jit=$jit label=$stop bytes=${image.size} result=${result.single()}")
            image
        } finally {
            store.cancel()
            if (jit) finishJit(report = false)
        }
    }

    withTimeout(30_000) {
        val reference = capture(false)
        val image = capture(true)
        check(reference.contentEquals(image))
        File(args[1]).writeBytes(image)
    }
}
