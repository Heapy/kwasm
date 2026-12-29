package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.fixtures.Optimized
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class CompiledRecoveryTest {
    private val config = settings.copy(fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend, checkpointInterval = 63)

    private suspend fun fuelSnapshot(prefix: Long, code: CompiledModule?): ByteArray = coroutineScope {
        val guest = instance(config.copy(initialFuel = prefix, listener = if (code == null) StepInterpreter else null), code)
        val store = guest.store
        val run = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("nested", i32(7)) }
        try {
            assertFalse(run.isCompleted, "prefix $prefix")
            store.awaitSnapshotCapturable()
            assertEquals(StoreStatus.WaitingForFuel, store.status.value)
            val snapshot = KwasmSnapshot.capture(guest)
            store.addFuel(200)
            val result = run.await()
            for (install in listOf(false, true)) {
                val target = Store(config)
                if (install) assertTrue(Optimized.install(target, contract))
                val resumed = KwasmSnapshot.restore(snapshot, contract, target, imports())
                target.addFuel(200)
                assertEquals(result, resumed.resume(), "prefix $prefix")
                assertEquals(guest.effects, resumed.effects)
                assertEquals(store.fuel, target.fuel)
                assertContentEquals(guest.memory.borrowBytes(), resumed.memory.borrowBytes())
                target.cancel()
            }
            snapshot
        } finally {
            store.cancel()
        }
    }

    @Test
    fun portableBytesAtEveryUnpaidInstructionInsideNestedCalls(): Unit = runBlocking {
        withTimeout(60_000) {
            val full = instance()
            full.invoke("nested", i32(7))
            val cost = settings.initialFuel - full.store.fuel
            assertTrue(full.store.compiledStats()!!.backedges >= 2)
            full.store.cancel()
            for (prefix in 0L until cost) {
                val expected = fuelSnapshot(prefix, null)
                for (code in procedureVariants + Optimized.artifact) {
                    assertContentEquals(expected, fuelSnapshot(prefix, code), "prefix $prefix ${code.id.spec.options}")
                }
            }
        }
    }

    private fun instrument(beforePoll: () -> Unit): Instance =
        instance(config, Optimized.artifact).also { it.store.observeCompiledBackedges(beforePoll) }

    @Test
    fun everyBackedgeCanPauseCancelAndResumeAtThePaidLabel(): Unit = runBlocking {
        withTimeout(30_000) {
            val slow = instance(config, null)
            val expected = slow.invoke("nested", i32(11))
            assertEquals(5, slow.effects)
            for (at in 1 until slow.effects) {
                var visited = 0
                lateinit var paused: Instance
                lateinit var handle: PauseHandle
                paused = instrument { if (++visited == at) handle = paused.store.requestPause() }
                val run = async(start = CoroutineStart.UNDISPATCHED) { paused.invoke("nested", i32(11)) }
                assertFalse(run.isCompleted)
                paused.store.awaitSnapshotCapturable()
                handle.awaitPaused()
                assertEquals(at, paused.effects)
                val state = paused.store.captureSnapshotState(paused)
                assertEquals(0, state.frames.last().controls.last().pc)
                assertEquals(config.checkpointInterval, state.instructionsUntilCheckpoint)
                val snapshot = KwasmSnapshot.capture(paused)
                handle.resume()
                assertEquals(expected, run.await())
                assertEquals(4, visited)
                assertEquals(slow.store.fuel, paused.store.fuel)
                val restored = KwasmSnapshot.restore(snapshot, contract, Store(config), imports())
                assertEquals(expected, restored.resume())
                assertEquals(slow.store.fuel, restored.store.fuel)
                assertEquals(slow.effects, restored.effects)
                restored.store.cancel()
                paused.store.cancel()

                var count = 0
                lateinit var cancelled: Instance
                cancelled = instrument { if (++count == at) cancelled.store.cancel() }
                assertFailsWith<CancellationException> { cancelled.invoke("nested", i32(11)) }
                assertEquals(at, count)
                assertEquals(at, cancelled.effects)
                assertTrue(cancelled.store.poisoned)
            }
            slow.store.cancel()
        }
    }

    @Test
    fun suspendedImportSpillsNestedOperandsAndDoesNotReplayGuestWrites(): Unit = runBlocking {
        withTimeout(30_000) {
            val images = mutableListOf<ByteArray>()
            for (artifact in listOf(null, Optimized.artifact) + procedureVariants) {
                val gate = CompletableDeferred<Unit>()
                var calls = 0
                val guest = instance(config, artifact, imports { args ->
                    assertEquals(i32(4), args)
                    calls++
                    gate.await()
                    i32(17)
                })
                guest.store.enableRegionProfiling(contract)
                val pending = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("outer", i32(4)) }
                guest.store.awaitSnapshotCapturable()
                assertEquals(StoreStatus.InHostImport, guest.store.status.value)
                assertEquals(1, guest.effects)
                if (artifact in procedureVariants) {
                    val child = assertNotNull(guest.store.compiledStats()?.procedures)
                    assertEquals(1L, child.entries)
                    assertEquals(1L, child.exits)
                    assertTrue(child.paid > 0)
                }
                val bytes = KwasmSnapshot.capture(guest)
                images += bytes
                gate.complete(Unit)
                assertEquals(i32(132), pending.await())
                assertEquals(1, calls)
                for (enable in listOf(false, true)) {
                    var replays = 0
                    val target = Store(config)
                    if (enable) assertTrue(Optimized.install(target, contract))
                    val copy = KwasmSnapshot.restore(bytes, contract, target, imports {
                        replays++
                        assertEquals(i32(4), it)
                        i32(17)
                    })
                    assertEquals(i32(132), copy.resume())
                    assertEquals(1, copy.effects)
                    assertEquals(1, replays)
                    assertEquals(guest.store.fuel, target.fuel)
                    if (enable) assertTrue(assertNotNull(target.compiledStats()).entries >= 2)
                    target.cancel()
                }
                guest.store.cancel()
            }
            for (image in images.drop(1)) assertContentEquals(images.first(), image)
        }
    }
}
