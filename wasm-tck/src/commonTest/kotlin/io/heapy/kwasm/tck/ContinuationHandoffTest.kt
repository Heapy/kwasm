package io.heapy.kwasm.tck

import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.GuestThreads
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.ThreadProgress
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// The second peer returns through the original prompt. Its caller then injects
// an exception into the first peer's parked try_table, preserving the earlier 5.
private fun handoffModule(byRef: Boolean, wait: Boolean = false): Module {
    val sync = if (wait) """
        (memory 4 4 shared (pagesize 1))
        (func (export "wake") (result i32)
          i32.const 0 i32.const 1 memory.atomic.notify)
    """ else ""
    val park = if (wait) """
        i32.const 0 i32.const 0 i64.const -1 memory.atomic.wait32
        if unreachable end
    """ else ""
    val inject = if (byRef) """
        block @rethrow (result exnref)
          try_table (catch_all_ref @rethrow)
            i32.const 37 struct.new @box throw @error
          end
          unreachable
        end
        global.get @saved $park resume_throw_ref @co
    """ else """
        i32.const 37 struct.new @box
        global.get @saved resume_throw @co @error
    """
    val wat = """
        (module
          (rec
            (type @peer (func (param (ref null @co)) (result i32)))
            (type @co (cont @peer)))
          (type @box (struct (field i32)))
          (tag @swap (result i32))
          (tag @error (param (ref @box)))
          (global @saved (mut (ref null @co)) (ref.null @co))
          $sync
          (elem declare func @first @second)
          (func @first (type @peer)
            block @catch (result (ref @box))
              try_table (catch @error @catch)
                local.get 0 switch @co @swap
                drop unreachable
              end
              unreachable
            end
            struct.get @box 0)
          (func @second (type @peer)
            local.get 0 global.set @saved i32.const 5)
          (func (export "run") (result i32)
            ref.func @second cont.new @co ref.func @first cont.new @co
            resume @co (on @swap switch)
            $inject
            i32.add)
          (func (export "again") (result i32)
            ref.null @co global.get @saved resume @co))
    """.replace('@', '$')
    val features = ModuleFeatures(stackSwitching = true, threads = wait, customPageSizes = wait)
    return Module.decode(WatComposer.compose(wat), features = features)
}

private const val BEFORE_INJECTION = 18L
private const val BY_REF = 21L
private const val DIRECT = 18L

private suspend fun atFuelCut(budget: Long, total: Long, module: Module): Unit = coroutineScope {
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = budget,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val source = Instance(Store(config), module, ResolvedImports())
    val target = Store(config)
    val running = async { source.invoke("run") }
    try {
        source.store.awaitSnapshotCapturable()
        val message = "budget $budget of $total"
        assertEquals(StoreStatus.WaitingForFuel, source.store.status.value, message)
        val bytes = KwasmSnapshot.capture(source)
        val guest = KwasmSnapshot.restore(bytes, module, target)
        assertContentEquals(bytes, KwasmSnapshot.capture(guest))
        if (budget == BEFORE_INJECTION) {
            // The payload is only reachable through the pending exception.
            assertEquals(1, target.gcHeapStats().structs)
        }
        target.addFuel(total - budget)
        assertEquals(listOf(Value.I32(42)), guest.resume(), message)
        assertEquals(0L, target.fuel, message)
        assertEquals(0, target.gcHeapStats().structs)
        target.addFuel(3)
        val trap = assertFailsWith<WasmTrap> { guest.invoke("again") }
        assertEquals(TrapKind.CONTINUATION_CONSUMED, trap.kind)
        assertEquals(2, trap.guestStack.first().instructionIndex)
        assertEquals(0L, target.fuel)
    } finally {
        running.cancelAndJoin()
        source.store.cancel()
        target.cancel()
    }
}

// The sleeper has the exception and one alias on its operand stack.
// The other alias is a global in the member image. They must share consumption.
internal suspend fun verifyHandoffTransfer(incoming: ByteArray?, quantum: Int = 1): ByteArray {
    val module = handoffModule(byRef = true, wait = true)
    val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = BY_REF + 5 + 3)
    val source = GuestThreads(Store(config), quantum = quantum)
    try {
        val sleeper = source.start(Instance(source.store, module, ResolvedImports()), "run")
        assertEquals(ThreadProgress.Deadlocked, source.run())
        assertEquals(BY_REF - BEFORE_INJECTION + 4, source.store.fuel)
        val bytes = ThreadSnapshot.capture(source)
        val input = incoming ?: bytes
        assertContentEquals(bytes, input)
        val target = ThreadSnapshot.restore(input, listOf(module), config)
        try {
            assertEquals(ThreadProgress.Deadlocked, target.progress())
            assertContentEquals(bytes, ThreadSnapshot.capture(target))
            assertEquals(1, target.store.gcHeapStats().structs)
            val root = target.instances.single()
            val notifier = target.start(root, "wake")
            assertEquals(ThreadProgress.Complete, target.run())
            assertEquals(listOf(Value.I32(1)), target.takeResult(notifier))
            assertEquals(listOf(Value.I32(42)), target.takeResult(sleeper))
            assertEquals(0L, target.store.fuel)
            assertEquals(0, target.store.gcHeapStats().structs)
            target.store.addFuel(3)
            val again = target.start(root, "again")
            val trap = assertFailsWith<WasmTrap> { target.run() }
            assertEquals(again, target.lastTrappedThread)
            assertEquals(TrapKind.CONTINUATION_CONSUMED, trap.kind)
            assertEquals(2, trap.guestStack.first().instructionIndex)
            assertEquals(0L, target.store.fuel)
        } finally {
            target.close()
        }
        if (incoming != null) println("kwasm handoff snapshot: restored external bytes")
        return bytes
    } finally {
        source.close()
    }
}

class ContinuationHandoffTest {
    @Test
    fun waitInsideExceptionHandoff(): Unit = runBlocking {
        for (quantum in listOf(1, 16_384)) verifyHandoffTransfer(null, quantum)
    }

    @Test
    fun injectIntoSwitchedHandlerAtEveryFuelCut(): Unit = runBlocking {
        withTimeout(60_000L) {
            for (byRef in listOf(true, false)) {
                val module = handoffModule(byRef)
                val total = if (byRef) BY_REF else DIRECT
                val seen = mutableListOf<Int>()
                val store = Store(StoreConfig(
                    fuelEnabled = true, initialFuel = total, checkpointInterval = 1,
                    instructionCosts = InstructionCostTable { seen.add(it.opcode); 1L },
                ))
                try {
                    assertEquals(listOf(Value.I32(42)), Instance(store, module, ResolvedImports()).invoke("run"))
                    assertEquals(0L, store.fuel)
                } finally {
                    store.cancel()
                }
                assertEquals(total.toInt(), seen.size)
                val injection = if (byRef) 0xe5 else 0xe4
                assertEquals(listOf(0xe0, 0xe0, 0xe3, 0xe6, injection), seen.filter { it in 0xe0..0xe6 })
                if (byRef) assertEquals(BEFORE_INJECTION.toInt(), seen.indexOf(injection))
                for (cut in 1 until total) atFuelCut(cut, total, module)
            }
        }
    }
}
