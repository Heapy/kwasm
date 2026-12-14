package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RestoredHostCallTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (import "host" "one" (func (result i32)))
          (import "host" "pair" (func (result i32 i32)))
          (export "root" (func 0))
          (export "pair" (func 1))
          (func (export "add") (result i32) i32.const 5 call 0 i32.add))
    """.trimIndent()))

    private fun store(slots: Int, observer: ExecutionListener? = null) = Store(StoreConfig(
        canonicalizeNaNs = true,
        limits = ExecutionLimits(maxValueStackSlots = slots),
        listener = observer,
    ))

    private fun imports(value: suspend () -> Int) = ResolvedImports(functions = listOf(
        HostImport(module.functionType(0)) { listOf(Value.I32(value())) },
        HostImport(module.functionType(1)) { listOf(Value.I32(value()), Value.I32(2)) },
    ))

    private suspend fun capture(action: String, slots: Int): ByteArray = withTimeout(30_000L) {
        coroutineScope {
            val source = Instance(store(slots), module, imports { awaitCancellation() })
            val invocation = async { source.invoke(action) }
            try {
                source.store.awaitSnapshotCapturable()
                KwasmSnapshot.capture(source)
            } finally {
                invocation.cancelAndJoin()
            }
        }
    }

    @Test
    fun rootImportResultsMustFitTheStack(): Unit = runBlocking {
        val instance = Instance(store(1), module, imports { 37 })
        assertEquals(TrapKind.STACK_EXHAUSTED, assertFailsWith<WasmTrap> { instance.invoke("pair") }.kind)
        assertEquals(StoreStatus.Idle, instance.store.status.value)
        assertEquals(listOf(Value.I32(37)), instance.invoke("root"))
    }

    @Test
    fun restoredResultsUseTheSameStackLimitBeforeTheNextInstruction(): Unit = runBlocking {
        val direct = Instance(store(1), module, imports { 37 })
        val original = assertFailsWith<WasmTrap> { direct.invoke("add") }
        assertEquals(TrapKind.STACK_EXHAUSTED, original.kind)
        for (action in listOf("add", "pair")) {
            val bytes = capture(action, 1)
            val restored = KwasmSnapshot.restore(bytes, module, store(1), imports { 37 })
            val trap = assertFailsWith<WasmTrap> { restored.resume() }
            assertEquals(original.kind, trap.kind)
            if (action == "add") assertEquals(original.guestStack, trap.guestStack)
        }
        val allowed = KwasmSnapshot.restore(capture("add", 2), module, store(2), imports { 37 })
        assertEquals(listOf(Value.I32(42)), allowed.resume())
    }

    @Test
    fun replayedImportsNotifyTheDestinationListenerOnce(): Unit = runBlocking {
        val events = mutableListOf<String>()
        val observer = object : ExecutionListener {
            override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
                events += "start $functionIndex"
            }

            override fun onCallFinished(instance: Instance, functionIndex: Int, results: List<Value>) {
                events += "finish $functionIndex"
            }
        }
        val restored = KwasmSnapshot.restore(capture("root", 1), module, store(1, observer), imports { 37 })
        assertEquals(listOf(Value.I32(37)), restored.resume())
        assertEquals(listOf("start 0", "finish 0"), events)
    }

    @Test
    fun aCancelledStoreCannotReplayHostSideEffects(): Unit = runBlocking {
        var calls = 0
        val restored = KwasmSnapshot.restore(capture("root", 1), module, store(1), imports { ++calls })
        restored.store.cancel()
        assertFailsWith<CancellationException> { restored.resume() }
        assertEquals(0, calls)
        assertEquals(StoreStatus.Poisoned, restored.store.status.value)
    }

    @Test
    fun aPauseBeforeResumeKeepsTheImportPendingWithoutCallingTheHost(): Unit = runBlocking {
        withTimeout(30_000L) {
            var calls = 0
            val bytes = capture("root", 1)
            val restored = KwasmSnapshot.restore(bytes, module, store(1), imports { ++calls })
            val pause = restored.store.requestPause()
            val invocation = async { restored.resume() }
            try {
                pause.awaitPaused()
                restored.store.awaitSnapshotCapturable()
                assertEquals(0, calls)
                assertEquals(0, restored.store.pendingImport?.functionIndex)
                assertContentEquals(bytes, KwasmSnapshot.capture(restored))
            } finally {
                pause.resume()
            }
            assertEquals(listOf(Value.I32(1)), invocation.await())
            assertEquals(1, calls)
        }
    }

    @Test
    fun replayedHostFailuresStillPropagateByIdentity(): Unit = runBlocking {
        val error = IllegalStateException("host failed")
        val restored = KwasmSnapshot.restore(capture("root", 1), module, store(1), imports { throw error })
        assertSame(error, assertFailsWith<IllegalStateException> { restored.resume() })
        assertEquals(StoreStatus.Idle, restored.store.status.value)
    }
}
