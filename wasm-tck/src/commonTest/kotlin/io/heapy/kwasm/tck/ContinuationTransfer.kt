package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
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
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// At instruction 26 the only live owner of the link is a suspended two-frame stack.
// Its first field points back to the same continuation through a consumed alias's replacement.
private val producer = """
    (module
      (type @producer (func (result i32)))
      (type @start (cont @producer))
      (type @pair (func (param i32 i32) (result i32)))
      (type @both (cont @pair))
      (type @one (func (param i32) (result i32)))
      (type @next (cont @one))
      (type @link (struct (field (mut (ref null @next))) (field i32)))
      (tag @yield (param i32) (result i32 i32))
      (global @old (mut (ref null @start)) (ref.null @start))
      (global @state (mut (ref null @next)) (ref.null @next))
      (global @holder (mut (ref null @link)) (ref.null @link))
      (elem declare func @make)
      (func @emit (param (ref @link)) (result i32)
        i32.const 5 i32.const 32 suspend @yield
        i32.add i32.add local.get 0 struct.get @link 1 i32.add)
      (func @make (type @producer) (local (ref null @link))
        ref.null @next i32.const 2 struct.new @link
        local.tee 0 global.set @holder
        local.get 0 ref.as_non_null call @emit)
      (func (export "run") (result i32) (local (ref null @both))
        block (result i32 (ref @both))
          ref.func @make cont.new @start global.set @old
          global.get @old resume @start (on @yield 0)
          return
        end
        local.set 0 local.get 0 cont.bind @both @next global.set @state
        global.get @holder global.get @state struct.set @link 0
        ref.null @link global.set @holder
        i32.const 3 global.get @state resume @next)
      (func (export "reuse") (result i32) i32.const 3 global.get @state resume @next)
      (func (export "restart") (result i32) global.get @old resume @start))
""".trimIndent().replace('@', '$')

private fun switchingModule() = Module.decode(
    WatComposer.compose(producer), features = ModuleFeatures(stackSwitching = true),
)

private const val TOTAL = 34L

internal suspend fun verifyContinuationTransfer(
    incoming: ByteArray?,
    budget: Long = 26L,
    module: Module = switchingModule(),
): ByteArray = coroutineScope {
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = budget,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val source = Instance(Store(config), module, ResolvedImports())
    val target = Store(config)
    val running = async { source.invoke("run") }
    try {
        source.store.awaitSnapshotCapturable()
        assertEquals(StoreStatus.WaitingForFuel, source.store.status.value, "budget $budget")
        val bytes = KwasmSnapshot.capture(source)
        val input = incoming ?: bytes
        assertContentEquals(bytes, input)
        if (budget == 26L) {
            assertEquals(1, source.store.gcHeapStats().structs)
            assertEquals(3, source.store.gcHeapStats().continuations)
            val limit = SnapshotLimits(maxFrames = 2)
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(source, limits = limit) }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(input, module, target, limits = limit) }
        }
        val guest = KwasmSnapshot.restore(input, module, target)
        assertContentEquals(bytes, KwasmSnapshot.capture(guest))
        target.addFuel(TOTAL - budget)
        assertEquals(listOf(Value.I32(42)), guest.resume(), "budget $budget")
        assertEquals(0L, target.fuel)
        assertEquals(0, target.gcHeapStats().structs)
        assertEquals(2, target.gcHeapStats().continuations)
        target.addFuel(5)
        for (export in listOf("reuse", "restart")) {
            val trap = assertFailsWith<WasmTrap> { guest.invoke(export) }
            assertEquals(TrapKind.CONTINUATION_CONSUMED, trap.kind)
            assertEquals(if (export == "reuse") 2 else 1, trap.guestStack.first().instructionIndex)
        }
        assertEquals(0L, target.fuel)
        if (incoming != null) println("kwasm continuation snapshot: restored external bytes")
        bytes
    } finally {
        running.cancelAndJoin()
        source.store.cancel()
        target.cancel()
    }
}

class ContinuationTransferTest {
    @Test
    fun optInAndExactMetering(): Unit = runBlocking {
        val failure = assertFailsWith<UnsupportedFeature> { Module.decode(WatComposer.compose(producer)) }
        assertEquals("stack-switching", failure.feature)
        val module = switchingModule()
        val seen = mutableListOf<Int>()
        for (step in listOf(true, false)) {
            val store = Store(StoreConfig(
                fuelEnabled = true, initialFuel = TOTAL, checkpointInterval = 1,
                instructionCosts = if (step) InstructionCostTable { seen.add(it.opcode); 1L } else null,
            ))
            try {
                assertEquals(listOf(Value.I32(42)), Instance(store, module, ResolvedImports()).invoke("run"))
                assertEquals(0L, store.fuel)
            } finally {
                store.cancel()
            }
        }
        assertEquals(TOTAL.toInt(), seen.size)
        assertEquals(listOf(0xe0, 0xe3, 0xe2, 0xe1, 0xe3), seen.filter { it in 0xe0..0xe6 })
    }

    @Test
    fun everyFuelCutRestoresWithoutRuntimeCode(): Unit = runBlocking {
        withTimeout(60_000L) {
            val module = switchingModule()
            for (cut in 1 until TOTAL) verifyContinuationTransfer(null, cut, module)
        }
    }

    @Test
    fun captureChargesTheGuestHeapBeforeRemovingTheFrames(): Unit = runBlocking {
        val store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = 96)))
        try {
            val trap = assertFailsWith<WasmTrap> { Instance(store, switchingModule(), ResolvedImports()).invoke("run") }
            assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
            assertEquals(listOf(0, 1, 2), trap.guestStack.map { it.functionIndex })
            assertEquals(2, trap.guestStack.first().instructionIndex)
            assertTrue(trap.message.orEmpty().contains("requested"))
        } finally {
            store.cancel()
        }
    }
}
