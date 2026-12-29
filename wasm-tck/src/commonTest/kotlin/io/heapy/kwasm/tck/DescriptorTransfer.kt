package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

// After init returns, only the hidden descriptor slot keeps the second node alive.
// Its sole mutable field must point back to the original object after transfer.
private val described = """
    (module
      (rec
        (type @s (descriptor @d) (struct (field i32)))
        (type @d (describes @s) (struct (field (mut (ref null @s))))))
      (global @root (mut (ref null (exact @s))) (ref.null none))
      (func @init (local (ref null (exact @d)))
        struct.new_default @d local.set 0
        i32.const 41 local.get 0 struct.new_desc @s global.set @root
        local.get 0 global.get @root struct.set @d 0)
      (func (export "run") (result i32) (local (ref null (exact @d)))
        call @init
        global.get @root ref.get_desc @s local.set 0
        global.get @root local.get 0 ref.cast_desc_eq (ref (exact @s)) struct.get @s 0
        local.get 0 struct.get @d 0 global.get @root ref.eq i32.add)
      (func (export "mismatch")
        global.get @root struct.new_default @d ref.cast_desc_eq (ref @s) drop)
      (func (export "branch") (result i32)
        block (result (ref null eq))
          global.get @root struct.new_default @d
          br_on_cast_desc_eq_fail 0 (ref null eq) (ref @s)
          unreachable
        end
        global.get @root ref.eq)
      (func (export "null") ref.null none struct.new_default_desc @s drop))
""".trimIndent().replace('@', '$')

private fun descriptorModule() = Module.decode(
    WatComposer.compose(described), features = ModuleFeatures(customDescriptors = true),
)

internal suspend fun verifyDescriptorTransfer(incoming: ByteArray?): ByteArray = coroutineScope {
    val module = descriptorModule()
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 10L,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val source = Instance(Store(config), module, ResolvedImports())
    val target = Store(config)
    val running = async { source.invoke("run") }
    try {
        source.store.awaitSnapshotCapturable()
        assertEquals(StoreStatus.WaitingForFuel, source.store.status.value)
        val stats = source.store.gcHeapStats()
        assertEquals(2, stats.structs)
        assertEquals(56L, stats.liveBytes)
        val limit = SnapshotLimits(maxHeapValues = 2)
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(source, limits = limit) }
        val bytes = KwasmSnapshot.capture(source)
        val input = incoming ?: bytes
        assertContentEquals(bytes, input)
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(input, module, target, limits = limit) }
        // The last two references are the hidden descriptor and its mutable back edge.
        val self = input.copyOf()
        assertContentEquals("090101000000090100000000".hexToByteArray(), self.copyOfRange(self.size - 12, self.size))
        self[self.size - 10] = 0
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(self, module, target) }
        val guest = KwasmSnapshot.restore(input, module, target)
        assertContentEquals(input, KwasmSnapshot.capture(guest))
        target.addFuel(12)
        assertEquals(listOf(Value.I32(42)), guest.resume())
        assertEquals(0L, target.fuel)
        assertEquals(2, target.gcHeapStats().structs)
        target.addFuel(20)
        assertEquals(listOf(Value.I32(1)), guest.invoke("branch"))
        for ((name, kind, pc) in listOf(
            Triple("mismatch", TrapKind.DESCRIPTOR_CAST_FAILURE, 2),
            Triple("null", TrapKind.NULL_DESCRIPTOR, 1),
        )) {
            val fuel = target.fuel
            val trap = assertFailsWith<WasmTrap> { guest.invoke(name) }
            assertEquals(kind, trap.kind)
            assertEquals(pc, trap.guestStack.first().instructionIndex)
            assertEquals(fuel - pc - 1L, target.fuel)
        }
        if (incoming != null) println("kwasm descriptor snapshot: restored external bytes")
        bytes
    } finally {
        running.cancelAndJoin()
        source.store.cancel()
        target.cancel()
    }
}

class DescriptorTransferTest {
    @Test
    fun requiresOptInForDecodingAndValidation() {
        val error = assertFailsWith<UnsupportedFeature> { Module.decode(WatComposer.compose(described)) }
        assertEquals("custom-descriptors", error.feature)
        val module = descriptorModule()
        assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(module) }
    }

    @Test
    fun quotaChargesTheDescriptorSlotWhileOperandsAreStillLive(): Unit = runBlocking {
        val store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = 55)))
        try {
            val guest = Instance(store, descriptorModule(), ResolvedImports())
            val trap = assertFailsWith<WasmTrap> { guest.invoke("run") }
            assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
            assertEquals(listOf(0, 1), trap.guestStack.map { it.functionIndex })
            assertEquals(4, trap.guestStack.first().instructionIndex)
            assertEquals(1L, store.gcHeapStats().allocatedObjects)
        } finally {
            store.cancel()
        }
    }
}
