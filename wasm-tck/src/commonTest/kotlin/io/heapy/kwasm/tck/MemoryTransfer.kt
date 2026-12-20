package io.heapy.kwasm.tck

import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope

/** Keep a 64-bit guest address live across the transfer. Read both sides of 4 GiB after resumption. */
internal suspend fun verifyMemoryTransfer(incoming: ByteArray?): ByteArray = coroutineScope {
    val module = Module.decode(WatComposer.compose("""
        (module (memory i64 65537)
          (func (export "run") (result i32 i64 i64)
            i64.const 4294967295 i32.load8_u
            i64.const 4294967299 i64.load
            memory.size))
    """.trimIndent()))
    val config = StoreConfig(
        canonicalizeNaNs = true,
        fuelEnabled = true, initialFuel = 1, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val limits = SnapshotLimits(maxTotalMemoryBytes = 65_537L * 65_536)
    val source = Instance(Store(config), module, ResolvedImports())
    val target = Store(config)
    val memory = source.memories.single()
    memory.fill(0, 1L shl 32, -95)
    memory.storeI64(4_294_967_299L, 0x1122_3344_5566_7788L)
    val running = async { source.invoke("run") }
    try {
        source.store.awaitSnapshotCapturable()
        assertEquals(StoreStatus.WaitingForFuel, source.store.status.value)
        val bytes = KwasmSnapshot.capture(source, limits = limits)
        val input = incoming ?: bytes
        assertContentEquals(bytes, input)
        val guest = KwasmSnapshot.restore(input, module, target, limits = limits)
        assertContentEquals(bytes, KwasmSnapshot.capture(guest, limits = limits))
        assertEquals(1L, target.storageStats().memoryCapacityPages)
        target.addFuel(4)
        assertEquals(listOf(Value.I32(161), Value.I64(0x1122_3344_5566_7788L), Value.I64(65_537L)), guest.resume())
        assertEquals(0L, target.fuel)
        if (incoming != null) println("kwasm memory64 snapshot: restored external bytes")
        bytes
    } finally {
        running.cancelAndJoin()
        source.store.cancel()
        target.cancel()
    }
}
