package io.heapy.kwasm.snapshot

import io.heapy.kwasm.GuestFunctionAddress
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SnapshotOwnerTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (import "host" "get" (func (result i32)))
          (export "direct" (func 0))
          (func (export "nested") (result i32) call 0 i32.const 1 i32.add)
          (func (export "tail") (result i32) return_call 0)
          (func (export "other") (result i32) i32.const 7))
    """.trimIndent()))

    private fun store() = Store(StoreConfig(canonicalizeNaNs = true))

    private fun guest(store: Store, answer: (() -> Int)? = null): Instance =
        Instance(store, module, ResolvedImports(functions = listOf(
            HostImport(module.functionType(0)) {
                if (answer == null) awaitCancellation()
                listOf(Value.I32(answer()))
            },
        )))

    private suspend fun <T> parked(
        source: Instance,
        action: String,
        check: () -> T,
    ): T = withTimeout(30_000L) {
        coroutineScope {
            val invocation = async { source.invoke(action) }
            try {
                source.store.awaitSnapshotCapturable()
                check()
            } finally {
                invocation.cancelAndJoin()
            }
        }
    }

    private suspend fun snapshot(action: String): ByteArray {
        val source = guest(store())
        return parked(source, action) { KwasmSnapshot.capture(source) }
    }

    @Test
    fun rootAndTailImportsHaveAnOwnerEvenWhenThereAreNoFrames(): Unit = runBlocking {
        for (action in listOf("direct", "tail")) {
            val store = store()
            val source = guest(store)
            val unrelated = guest(store)
            parked(source, action) {
                val expected = KwasmSnapshot.capture(source)
                assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(unrelated) }
                assertContentEquals(expected, KwasmSnapshot.capture(source))
            }
        }
    }

    @Test
    fun aForeignHostImportCannotBeCapturedWithLocalFrames(): Unit = runBlocking {
        val store = store()
        val hostOwner = guest(store)
        val alias = HostImport(module.functionType(0), GuestFunctionAddress(hostOwner, 0)) {
            error("alias invoked as a host function")
        }
        val caller = Instance(store, module, ResolvedImports(functions = listOf(alias)))
        parked<Unit>(caller, "nested") {
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(caller) }
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(hostOwner) }
        }
    }

    @Test
    fun aLocalHostCallCannotBeRestoredAsAGuestAlias(): Unit = runBlocking {
        val store = store()
        val provider = guest(store) { 17 }
        val alias = HostImport(module.functionType(0), GuestFunctionAddress(provider, 3)) {
            error("guest function has no local host adapter")
        }
        val target = Instance(store, module, ResolvedImports(functions = listOf(alias)))
        val bytes = snapshot("nested")
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertEquals(StoreStatus.Idle, store.status.value)
        assertEquals(listOf(Value.I32(8)), target.invoke("nested"))
    }

    @Test
    fun pausedGuestFramesCanOnlyBeResumedByTheirRestoredInstance(): Unit = runBlocking {
        val source = guest(store()) { 1 }
        source.store.requestPause()
        val bytes = parked(source, "other") { KwasmSnapshot.capture(source) }
        val target = guest(store()) { 2 }
        val unrelated = guest(target.store) { 3 }
        KwasmSnapshot.restore(bytes, target)
        assertFailsWith<SnapshotStateException> { unrelated.resume() }
        assertContentEquals(bytes, KwasmSnapshot.capture(target))
        assertEquals(listOf(Value.I32(7)), target.resume())
    }

    @Test
    fun resumingTheWrongInstanceNeverCallsItsHostOrConsumesTheSnapshot(): Unit = runBlocking {
        for (action in listOf("direct", "nested", "tail")) {
            val bytes = snapshot(action)
            val store = store()
            var calls = 0
            val target = guest(store) { 41 }
            val other = guest(store) {
                calls++
                99
            }
            KwasmSnapshot.restore(bytes, target)
            assertFailsWith<SnapshotStateException> { other.resume() }
            assertEquals(0, calls)
            assertTrue(store.hasRestoredExecution)
            assertEquals(StoreStatus.Paused, store.status.value)
            assertContentEquals(bytes, KwasmSnapshot.capture(target))
            assertEquals(listOf(Value.I32(if (action == "nested") 42 else 41)), target.resume())
            assertEquals(listOf(Value.I32(7)), other.invoke("other"))
        }
    }

    @Test
    fun cancellingTheStoreWakesAReplayedPendingImport(): Unit = runBlocking {
        val bytes = snapshot("nested")
        val entered = CompletableDeferred<Unit>()
        val store = store()
        val target = Instance(store, module, ResolvedImports(functions = listOf(
            HostImport(module.functionType(0)) {
                entered.complete(Unit)
                awaitCancellation()
            },
        )))
        KwasmSnapshot.restore(bytes, target)
        val caller = async { target.resume() }
        try {
            withTimeout(5_000) {
                entered.await()
                store.cancel()
                caller.join()
                assertFailsWith<CancellationException> { caller.await() }
                assertEquals(StoreStatus.Poisoned, store.status.value)
                assertEquals(null, store.pendingImport)
            }
        } finally {
            caller.cancelAndJoin()
        }
    }

    @Test
    fun startingANewCallDoesNotSilentlyDiscardARestoredContinuation(): Unit = runBlocking {
        val bytes = snapshot("nested")
        val target = guest(store()) { 41 }
        KwasmSnapshot.restore(bytes, target)
        assertFailsWith<SnapshotStateException> { target.invoke("other") }
        assertContentEquals(bytes, KwasmSnapshot.capture(target))
        assertEquals(listOf(Value.I32(42)), target.resume())
    }
}
