@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotHooks
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.FixedWasiClock
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiDirectory
import io.heapy.kwasm.wasi.WasiFileHandle
import io.heapy.kwasm.wasi.WasiInput
import io.heapy.kwasm.wasi.WasiOutput
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wasi.WasiRandom
import io.heapy.kwasm.wasi.WasiSnapshotResourceHooks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal const val CHECKPOINT = "build/jvm-command.kwasm"
internal const val GUEST = "build/compileSync/wasmWasi/main/productionExecutable/kotlin/kwasm-samples-wasi-cli.wasm"

/** Park immediately before the first write so replay cannot duplicate a visible effect. */
internal fun transferCommand(guest: ByteArray, incoming: ByteArray? = null): ByteArray = runBlocking {
    withTimeout(60_000L) {
        val limits = ModuleValidationLimits(allowInertV128Types = true)
        val config = StoreConfig(canonicalizeNaNs = true, limits = ExecutionLimits(maxGcHeapBytes = 1_048_576))
        val output = BufferWasiOutput()
        val wasi = WasiConfig(
            arguments = listOf("sum.wasm", "10", "-3", "35"),
            standardOutput = output,
            random = WasiRandom { it.fill(3) },
            clock = FixedWasiClock(),
        )
        val hooks = StandardStreams(wasi)
        val writing = CompletableDeferred<Unit>()
        val source = WasiPreview1(wasi.copy(standardOutput = WasiOutput {
            writing.complete(Unit)
            awaitCancellation()
        }))
        val parked = source.instantiate(Store(config), Module.decode(guest, limits))
        val job = async {
            parked.runStart()
            parked.invoke("_start")
        }
        val (snapshot, live) = try {
            writing.await()
            parked.store.awaitSnapshotCapturable()
            KwasmSnapshot.capture(parked, hooks) to parked.store.gcHeapStats()
        } finally {
            job.cancelAndJoin()
            parked.store.cancel()
            source.close()
        }
        assertTrue(live.arrays > 0 && live.structs > 0)
        assertEquals("", output.text())
        if (incoming != null) assertContentEquals(snapshot, incoming)
        val bytes = incoming ?: snapshot
        val destination = WasiPreview1(wasi)
        val target = destination.instantiate(Store(config), Module.decode(guest, limits))
        try {
            KwasmSnapshot.restore(bytes, target, hooks)
            assertContentEquals(bytes, KwasmSnapshot.capture(target, hooks))
            val restored = target.store.gcHeapStats()
            assertEquals(live.liveBytes, restored.liveBytes)
            assertEquals(live.arrays, restored.arrays)
            assertEquals(live.structs, restored.structs)
            target.resume()
            assertEquals("sum = 42\n", output.text())
        } finally {
            target.store.cancel()
            destination.close()
        }
        snapshot
    }
}

/** Only the three standard streams have a meaning in this command's new process. */
private class StandardStreams(private val target: WasiConfig) : SnapshotHooks, WasiSnapshotResourceHooks {
    override fun externalizeInput(fd: Int, input: WasiInput) = byteArrayOf(0).takeIf { fd == 0 }
    override fun rehydrateInput(fd: Int, key: ByteArray) =
        target.standardInput.takeIf { fd == 0 && key.contentEquals(byteArrayOf(0)) }

    override fun externalizeOutput(fd: Int, output: WasiOutput) = byteArrayOf(fd.toByte()).takeIf { fd in 1..2 }
    override fun rehydrateOutput(fd: Int, key: ByteArray): WasiOutput? {
        if (!key.contentEquals(byteArrayOf(fd.toByte()))) return null
        return when (fd) {
            1 -> target.standardOutput
            2 -> target.standardError
            else -> null
        }
    }

    override fun externalizeExternRef(handle: Int): ByteArray? = null
    override fun rehydrateExternRef(key: ByteArray): Int? = null
    override fun externalizeDirectory(fd: Int, directory: WasiDirectory): ByteArray? = null
    override fun rehydrateDirectory(fd: Int, key: ByteArray): WasiDirectory? = null
    override fun externalizeFile(fd: Int, file: WasiFileHandle): ByteArray? = null
    override fun rehydrateFile(fd: Int, key: ByteArray): WasiFileHandle? = null
}
