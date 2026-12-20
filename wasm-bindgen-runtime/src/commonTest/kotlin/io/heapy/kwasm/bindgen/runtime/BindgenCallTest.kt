package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.bindgen.WasmBindgenLimitExceeded
import io.heapy.kwasm.bindgen.WasmGuestRuntimeLimits
import io.heapy.kwasm.bindgen.WasmGuestRuntimeProtocolException
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.wat.WatComposer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BindgenCallTest {
    private enum class Phase { Allocate, Dispatch, Free }

    private fun module(phase: Phase): Module {
        fun pause(at: Phase) = if (phase == at) "call 0" else ""
        return Module.decode(WatComposer.compose("""
            (module
                (import "h" "pause" (func))
                (memory (export "memory") 1)
                (global (mut i32) (i32.const 0))
                (func (export "__kwasm_bindgen_alloc_v1") (param i32) (result i32) ${pause(Phase.Allocate)} i32.const 16)
                (func (export "__kwasm_bindgen_free_v1") (param i32 i32)
                   ${pause(Phase.Free)}
                   i32.const 2048 global.get 0 i32.const 4 i32.mul i32.add local.get 0 i32.store
                   global.get 0 i32.const 1 i32.add global.set 0)
                (func (export "__kwasm_bindgen_invoke_v1") (param i32 i32) (result i64)
                   ${pause(Phase.Dispatch)} i32.const 1024 i32.const 42 i32.store8 i64.const 4294968320))
        """.trimIndent()))
    }

    private val module = module(Phase.Dispatch)

    private fun instance(
        store: Store = Store(StoreConfig(canonicalizeNaNs = true)),
        module: Module = this.module,
        block: suspend () -> Unit = {},
    ): Instance {
        return Instance(store, module, ResolvedImports(functions = listOf(HostImport(module.functionType(0)) {
            block()
            emptyList()
        })))
    }

    private suspend fun call(inv: KwasmInstanceHostInvoker) =
        inv.invokeSuspend("example", "echo", byteArrayOf(21))

    @Test
    fun rejectsNestedSuspendAndBlockingCallsAcrossAdaptersAndStores(): Unit = runBlocking {
        withTimeout(5_000) {
            lateinit var first: KwasmInstanceHostInvoker
            lateinit var second: KwasmInstanceHostInvoker
            val other = instance {
                assertFailsWith<IllegalStateException> { call(first) }
            }
            val owner = instance {
                withContext(Dispatchers.Default) {
                    assertFailsWith<IllegalStateException> { call(first) }
                    assertFailsWith<IllegalStateException> { call(second) }
                }
                assertFailsWith<IllegalStateException> { second.invoke("example", "echo", byteArrayOf()) }
                assertContentEquals(byteArrayOf(42), call(other.asBindgenHostInvoker()))
            }
            first = owner.asBindgenHostInvoker()
            second = owner.asBindgenHostInvoker()
            assertContentEquals(byteArrayOf(42), call(first))
            assertEquals(Value.I32(2), owner.globals.single().value)
            assertEquals(Value.I32(2), other.globals.single().value)
            assertEquals(StoreStatus.Idle, owner.store.status.value)
        }
    }

    @Test
    fun queuesSuspendCallersPerStoreAndCancelsWaitersIndependently(): Unit = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val owner = instance {
                calls++
                entered.complete(Unit)
                release.await()
            }
            val sibling = instance(owner.store)
            val client = owner.asBindgenHostInvoker()
            val active = async { call(client) }
            entered.await()
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { call(client) }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { call(owner.asBindgenHostInvoker()) }
            val next = async(start = CoroutineStart.UNDISPATCHED) { call(sibling.asBindgenHostInvoker()) }
            assertFalse(queued.isCompleted)
            assertFalse(next.isCompleted)
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
            assertFailsWith<IllegalStateException> { client.invoke("example", "echo", byteArrayOf()) }
            assertEquals(1, calls)
            release.complete(Unit)
            for (result in listOf(active, queued, next)) assertContentEquals(byteArrayOf(42), result.await())
            assertEquals(2, calls)
            assertEquals(Value.I32(4), owner.globals.single().value)
            assertEquals(Value.I32(2), sibling.globals.single().value)
            assertEquals(StoreStatus.Idle, owner.store.status.value)
        }
    }

    private suspend fun suspendedCall(): ByteArray = coroutineScope {
        val source = instance { awaitCancellation() }
        val run = async { call(source.asBindgenHostInvoker()) }
        try {
            source.store.awaitSnapshotCapturable()
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.capture(source, limits = SnapshotLimits(maxHostParticipantStateBytes = 7))
            }
            KwasmSnapshot.capture(source)
        } finally {
            run.cancelAndJoin()
        }
    }

    private fun assertReleased(instance: Instance) {
        assertEquals(Value.I32(2), instance.globals.single().value)
        assertContentEquals(byteArrayOf(0, 4, 0, 0, 16, 0, 0, 0), instance.memories.single().load(2048, 8))
        assertEquals(StoreStatus.Idle, instance.store.status.value)
        assertEquals(null, instance.store.restoredHostProtocol)
    }

    @Test
    fun highWasm32AllocationsSurviveSuspensionAndRelease(): Unit = runBlocking {
        val high = Module.decode(WatComposer.compose("""
            (module
              (import "h" "pause" (func))
              (memory (export "memory") 65536)
              (func (export "__kwasm_bindgen_alloc_v1") (param i32) (result i32) i32.const 0x8000ffff)
              (func (export "__kwasm_bindgen_free_v1") (param i32 i32)
                local.get 0 i32.const 0 i32.store8)
              (func (export "__kwasm_bindgen_invoke_v1") (param i32 i32) (result i64)
                call 0 i32.const -1 i32.const 42 i32.store8 i64.const 0x1ffffffff))
        """.trimIndent()))
        val source = instance(module = high) { awaitCancellation() }
        val run = async { call(source.asBindgenHostInvoker()) }
        val bytes = try {
            withTimeout(10_000) { source.store.awaitSnapshotCapturable() }
            KwasmSnapshot.capture(source)
        } finally {
            run.cancelAndJoin()
        }
        val target = KwasmSnapshot.restore(bytes, high, Store(source.store.config), instance(module = high).imports)
        val memory = target.memories.single()
        assertEquals(0x4b, memory.loadByte(0x8000_ffffL))
        assertContentEquals(byteArrayOf(42), target.asBindgenHostInvoker().resume())
        assertEquals(0, memory.loadByte(0x8000_ffffL))
        assertEquals(0, memory.loadByte(0xffff_ffffL))
    }

    @Test
    fun restoresTheOuterCallAndReleasesResultThenRequestExactlyOnce(): Unit = runBlocking {
        withTimeout(10_000) {
            val control = instance()
            assertContentEquals(byteArrayOf(42), call(control.asBindgenHostInvoker()))
            assertReleased(control)
            val snapshot = suspendedCall()
            val target = instance()
            assertFailsWith<SnapshotFormatException> {
                KwasmSnapshot.restore(snapshot, target, limits = SnapshotLimits(maxHostParticipantStateBytes = 7))
            }
            assertEquals(StoreStatus.Idle, target.store.status.value)
            KwasmSnapshot.restore(snapshot, target)
            val invoker = target.asBindgenHostInvoker()
            assertEquals(KwasmInstanceHostInvoker.PROTOCOL, target.store.restoredHostProtocol)
            assertFailsWith<SnapshotStateException> { target.resume() }
            assertFailsWith<SnapshotStateException> { call(invoker) }
            val sibling = instance(target.store)
            assertFailsWith<SnapshotStateException> { sibling.asBindgenHostInvoker().resume() }
            assertFailsWith<WasmGuestRuntimeProtocolException> {
                target.asBindgenHostInvoker(WasmGuestRuntimeLimits(maxArgumentsBytes = 0)).resume()
            }
            assertEquals(Value.I32(0), target.globals.single().value)
            assertContentEquals(snapshot, KwasmSnapshot.capture(target))
            assertContentEquals(byteArrayOf(42), invoker.resume())
            assertFailsWith<SnapshotStateException> { invoker.resume() }
            assertReleased(target)
        }
    }

    @Test
    fun canCaptureDuringReplayAndFinishInAFreshInstance(): Unit = runBlocking {
        withTimeout(10_000) {
            val parked = instance { awaitCancellation() }
            KwasmSnapshot.restore(suspendedCall(), parked)
            val run = async { parked.asBindgenHostInvoker().resume() }
            val bytes = try {
                parked.store.status.first { it == StoreStatus.InHostImport }
                parked.store.awaitSnapshotCapturable()
                KwasmSnapshot.capture(parked)
            } finally {
                run.cancelAndJoin()
            }
            val target = KwasmSnapshot.restore(bytes, module, Store(parked.store.config), instance().imports)
            val limits = WasmGuestRuntimeLimits(maxResultBytes = 0)
            assertFailsWith<WasmBindgenLimitExceeded> { target.asBindgenHostInvoker(limits).resume() }
            assertReleased(target)
        }
    }

    @Test
    fun setupAndCleanupRejectCaptureWithoutInterruptingTheCaller(): Unit = runBlocking {
        withTimeout(10_000) {
            for (phase in listOf(Phase.Allocate, Phase.Free)) {
                val release = CompletableDeferred<Unit>()
                val owner = instance(module = module(phase)) { release.await() }
                val run = async { call(owner.asBindgenHostInvoker()) }
                owner.store.awaitSnapshotCapturable()
                assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(owner) }
                release.complete(Unit)
                assertContentEquals(byteArrayOf(42), run.await())
                assertReleased(owner)
            }
        }
    }
}
