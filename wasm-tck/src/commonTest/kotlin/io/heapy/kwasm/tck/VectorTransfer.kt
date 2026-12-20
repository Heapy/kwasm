package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private val addition = """
    (module
      (memory (export "memory") 1)
      (func (export "run")
        i32.const 32 i32.const 0 v128.load i32.const 16 v128.load i32x4.add v128.store))
""".trimIndent()

// The same guest assembled independently with wasm-tools 1.264.0.
private val binary = (
    "0061736d01000000010401600000030201000503010001071002066d656d" +
        "6f727902000372756e00000a1901170041204100fd0004004110fd000400fdae01fd0b04000b"
    ).hexToByteArray()

private val left = "ffffffffffffff7f4433221100000080".hexToByteArray()
private val right = "010000000100000004030201ffffffff".hexToByteArray()
private val sum = "000000000000008048362412ffffff7f".hexToByteArray()

private fun config(fuel: Long) = StoreConfig(
    canonicalizeNaNs = true,
    fuelEnabled = true,
    initialFuel = fuel,
    fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
)

private suspend fun guest(store: Store, module: Module): Instance {
    val instance = Instance(store, module, ResolvedImports())
    checkNotNull(instance.exportedMemory("memory")).store(0L, left + right)
    return instance
}

private suspend fun captureVectors(instance: Instance): ByteArray = coroutineScope {
    val invocation = async { instance.invoke("run") }
    try {
        val store = instance.store
        store.awaitSnapshotCapturable()
        assertEquals(StoreStatus.WaitingForFuel, store.status.value)
        val state = store.captureSnapshotState(instance)
        assertEquals(5, state.frames.single().controls.single().pc)
        assertEquals(listOf(Value.I32(32), Value.V128(left), Value.V128(right)), state.valueStack())
        assertEquals(0L, state.fuel)
        val bytes = KwasmSnapshot.capture(instance)
        (state.valueStack()[1] as Value.V128).bytes.fill(0)
        assertContentEquals(bytes, KwasmSnapshot.capture(instance))
        bytes
    } finally {
        invocation.cancelAndJoin()
    }
}

internal suspend fun verifyVectorSnapshot(incoming: ByteArray?): ByteArray = withTimeout(30_000L) {
    val module = Module.decode(WatComposer.compose(addition))
    val baseline = Store(config(7))
    val source = Store(config(5))
    val target = Store(config(0))
    try {
        val reference = guest(baseline, Module.decode(binary))
        assertEquals(emptyList(), reference.invoke("run"))
        val memory = reference.memories.single().load(0, 65536)
        assertContentEquals(left + right + sum, memory.copyOf(48))
        assertEquals(0L, baseline.fuel)
        val encoded = captureVectors(guest(source, module))
        assertTrue(encoded.size >= memory.size)
        val snapshot = incoming ?: encoded
        assertContentEquals(encoded, snapshot)
        val restored = KwasmSnapshot.restore(snapshot, module, target)
        assertContentEquals(encoded, KwasmSnapshot.capture(restored))
        target.addFuel(2)
        assertEquals(emptyList(), restored.resume())
        assertContentEquals(memory, restored.memories.single().load(0, 65536))
        assertEquals(baseline.fuel, target.fuel)
        assertEquals(StoreStatus.Idle, target.status.value)
        if (incoming != null) println("kwasm vector snapshot: restored external bytes")
        encoded
    } finally {
        baseline.cancel()
        source.cancel()
        target.cancel()
    }
}

class VectorTransferTest {
    @Test
    fun chargeAndObserveEverySourceInstructionOnce(): Unit = runBlocking {
        val charged = mutableListOf<Int>()
        val checkpoints = mutableListOf<Int>()
        val store = Store(config(21).copy(
            instructionCosts = InstructionCostTable { charged.add(it.opcode); 3L },
            listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    if (instructionIndex != null) checkpoints.add(instructionIndex)
                }
            },
            checkpointInterval = 1,
        ))
        try {
            val instance = guest(store, Module.decode(binary))
            instance.invoke("run")
            assertEquals(listOf(0x41, 0x41, 0xfd, 0x41, 0xfd, 0xaefd, 0xbfd), charged)
            assertEquals((0..6).toList(), checkpoints.takeLast(7))
            assertEquals(0L, store.fuel)
            assertContentEquals(sum, instance.memories.single().load(32L, 16))
        } finally {
            store.cancel()
        }
    }

    @Test
    fun constantInitializesGlobalWithoutChangingNanPayloads(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (global v128 (v128.const f32x4 nan:0x1234 -nan:0x4321 -0 inf))
              (func (export "get") (result v128) global.get 0))
        """))
        val store = Store(config(1))
        try {
            val value = Instance(store, module, ResolvedImports()).invoke("get").single() as Value.V128
            assertContentEquals("3412807f214380ff000000800000807f".hexToByteArray(), value.bytes)
        } finally {
            store.cancel()
        }
    }
}
