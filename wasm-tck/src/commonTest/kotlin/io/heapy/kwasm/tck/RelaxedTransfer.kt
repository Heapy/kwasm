package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

private val operands = """
    v128.const i32x4 0x3f800001 0x3f800001 0x3f800001 0x3f800001
    v128.const i32x4 0x3f7ffffe 0x3f7ffffe 0x3f7ffffe 0x3f7ffffe
    v128.const f32x4 -1 -1 -1 -1
"""

// (1 + 2^-23) * (1 - 2^-23) - 1 is +0 after two roundings and -2^-46 with FMA.
// Keep one completed result under a second operation at every suspension point.
private val relaxed = """
    (module
      (import "host" "identity" (func (param v128) (result v128)))
      (func (export "run") (result v128 v128)
        $operands f32x4.relaxed_madd
        $operands call 0 f32x4.relaxed_madd))
"""

private fun identity(park: Boolean = false): ResolvedImports {
    val type = FuncType(listOf(ValType.V128), listOf(ValType.V128))
    return ResolvedImports(functions = listOf(HostImport(type) { arguments ->
        if (park) {
            (arguments.single() as Value.V128).bytes.fill(0)
            awaitCancellation()
        }
        arguments
    }))
}

private enum class Stop(val file: String, val status: StoreStatus) {
    Pause("pause.bin", StoreStatus.Paused),
    Fuel("fuel.bin", StoreStatus.WaitingForFuel),
    Import("import.bin", StoreStatus.InHostImport),
}

private fun relaxedConfig(fuel: Long, pause: Boolean = false) = StoreConfig(
    canonicalizeNaNs = true,
    fuelEnabled = true,
    initialFuel = fuel,
    fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    checkpointInterval = 1,
    listener = if (!pause) null else object : ExecutionListener {
        override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
            if (functionIndex == 1 && instructionIndex == 8) store.requestPause()
        }
    },
)

private suspend fun captureRelaxed(source: Instance, stop: Stop): ByteArray = coroutineScope {
    val invocation = async { source.invoke("run") }
    try {
        val store = source.store
        store.awaitSnapshotCapturable()
        assertEquals(stop.status, store.status.value)
        val state = store.captureSnapshotState(source)
        assertEquals(8, state.frames.single().controls.single().pc)
        assertEquals(Value.V128(ByteArray(16)), state.valueStack().first())
        if (stop == Stop.Import) {
            val value = checkNotNull(state.pendingImport).arguments().single() as Value.V128
            assertContentEquals("000080bf".repeat(4).hexToByteArray(), value.bytes)
        }
        KwasmSnapshot.capture(source)
    } finally {
        invocation.cancelAndJoin()
    }
}

internal suspend fun verifySnapshotTransfers(
    input: (String) -> ByteArray?,
    output: (String, ByteArray) -> Unit,
    components: ((String) -> ByteArray)? = null,
) {
    if (components != null) verifyHttpServiceTransfers(components, input, output)
    verifyLocalTransfers(input, output)
}

private suspend fun verifyLocalTransfers(
    input: (String) -> ByteArray?,
    output: (String, ByteArray) -> Unit,
) = withTimeout(60_000L) {
    verifyComponentTransfers(input, output)
    output("vector.bin", verifyVectorSnapshot(input("vector.bin")))
    output("memory64.bin", verifyMemoryTransfer(input("memory64.bin")))
    output("continuation.bin", verifyContinuationTransfer(input("continuation.bin")))
    output("handoff.bin", verifyHandoffTransfer(input("handoff.bin")))
    output("segment.bin", verifySegmentTransfer(input("segment.bin")))
    output("descriptor.bin", verifyDescriptorTransfer(input("descriptor.bin")))
    output("threads.bin", verifyThreadTransfer(input("threads.bin")))
    output("numeric.bin", verifyNumericTransfer(input("numeric.bin")))
    val module = Module.decode(WatComposer.compose(relaxed))
    val baseline = Store(relaxedConfig(9))
    try {
        val reference = Instance(baseline, module, identity()).invoke("run")
        assertEquals(List(2) { Value.V128(ByteArray(16)) }, reference)
        assertEquals(0L, baseline.fuel)
        for (stop in Stop.entries) {
            val source = Store(relaxedConfig(if (stop == Stop.Fuel) 8 else 9, stop == Stop.Pause))
            val target = Store(relaxedConfig(0))
            try {
                val encoded = captureRelaxed(Instance(source, module, identity(stop == Stop.Import)), stop)
                val incoming = input(stop.file)
                val snapshot = incoming ?: encoded
                assertContentEquals(encoded, snapshot, stop.file)
                val restored = KwasmSnapshot.restore(snapshot, module, target, identity())
                assertContentEquals(snapshot, KwasmSnapshot.capture(restored))
                if (stop == Stop.Fuel) target.addFuel(1)
                assertEquals(reference, restored.resume(), stop.file)
                assertEquals(baseline.fuel, target.fuel)
                assertEquals(StoreStatus.Idle, target.status.value)
                if (incoming != null) println("kwasm ${stop.file} snapshot: restored external bytes")
                output(stop.file, encoded)
            } finally {
                source.cancel()
                target.cancel()
            }
        }
    } finally {
        baseline.cancel()
    }
}
