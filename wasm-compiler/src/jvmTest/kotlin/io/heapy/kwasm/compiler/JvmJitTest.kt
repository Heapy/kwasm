package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Optimized
import io.heapy.kwasm.fixtures.contractBytes
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

class JvmJitTest {
    private val cache = SharedCodeCache(100_000, timeout = 5.seconds)
    private val loop = index("loop")
    private val path = listOf(0)

    @Test
    fun closedLoopSelectionDoesNotReuseCachedCodeWithCallExits(): Unit = runBlocking {
        val function = index("inlineLoop")
        val closed = KwasmCompiler(contract, JvmGenerator(true, closedLoopsOnly = true))
        assertEquals(Compilation.Declined(Refusal.NoClosedLoop), closed.compileRegion(function, path))
        val slow = instance(settings.copy(instructionCosts = InstructionCostTable { 1L }), null)
        val expected = slow.invoke("inlineLoop", i32(8))
        for (closedOnly in listOf(false, true)) {
            val guest = instance(artifact = null)
            val store = guest.store
            assertTrue(store.installJvmLoop(contract, function, path, 1, cache, closedOnly))
            assertEquals(expected, guest.invoke("inlineLoop", i32(8)))
            assertEquals(slow.store.fuel, store.fuel)
            assertEquals(!closedOnly, store.compiledStats()!!.entries > 0)
            assertEquals(1, cache.size)
            store.cancel()
        }
        slow.store.cancel()
    }

    @Test
    fun firstEntrySeesPaidLabelArgumentsAndCanReuseCodeAfterRedecoding(): Unit = runBlocking {
        val bytes = WatComposer.compose("""
            (module (func (export "f") (param i32) (result i64)
              i64.const 7 local.get 0
              loop (param i64 i32) (result i64)
                local.set 0 i64.const 3 i64.add
                local.get 0 i32.const 1 i32.sub local.tee 0 local.get 0 br_if 0 drop
              end))
        """)
        var builds = 0
        val entries = mutableListOf<List<Long>>()
        for (n in listOf(7, 12)) {
            val module = Module.decode(bytes)
            val store = Store(settings)
            val location = mutableListOf(2)
            assertTrue(store.installJitLoop(module, 0, location, 2, cache, JvmGenerator(true)) { code, _ ->
                builds++
                val hidden = code.defineHidden()
                GeneratedCode(CompiledRegion(hidden.layout) { frame, block ->
                    entries += frame.slots.take(3)
                    hidden.code.run(frame, block)
                }, code.bytes.size)
            })
            assertFalse(store.installJvmLoop(module, 0, location, 1, cache))
            location.clear()
            val guest = Instance.instantiate(store, module)
            val slow = Instance.instantiate(Store(settings.copy(instructionCosts = InstructionCostTable { 1L })), module)
            assertEquals(slow.invoke("f", i32(n)), guest.invoke("f", i32(n)))
            assertEquals(n - 3L, store.compiledStats()!!.backedges)
            assertEquals(slow.store.fuel, store.fuel)
            assertEquals(1, builds)
            assertEquals(listOf(n - 2L, 13L, n - 2L), entries.last())
            slow.store.cancel()
            store.cancel()
        }
        assertEquals(2, entries.size)
        assertEquals(1, cache.size)
    }

    @Test
    fun suspensionAtEachCompiledBackedgeRestoresThePaidPCWithOrWithoutCode(): Unit = runBlocking {
        withTimeout(30_000) {
            val reference = instance(artifact = null)
            val expected = reference.invoke("nested", i32(13))
            val fuel = reference.store.fuel
            for (at in 1..4) {
                val guest = instance(artifact = null)
                val store = guest.store
                var visited = 0
                lateinit var pause: PauseHandle
                assertTrue(store.installJvmLoop(contract, loop, path, 1, cache))
                store.observeCompiledBackedges { if (++visited == at) pause = store.requestPause() }
                val pending = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("nested", i32(13)) }
                assertFalse(pending.isCompleted)
                store.awaitSnapshotCapturable()
                pause.awaitPaused()
                assertEquals(at + 1, guest.effects)
                assertEquals(0, store.captureSnapshotState(guest).frames.last().controls.last().pc)
                val snapshot = KwasmSnapshot.capture(guest)
                assertEquals(1, store.compiledStats()!!.exits)
                pause.resume()
                assertEquals(expected, pending.await())
                assertEquals(fuel, store.fuel)
                for (aot in listOf(false, true)) {
                    val target = Store(settings)
                    if (aot) assertTrue(Optimized.install(target, contract))
                    val copy = KwasmSnapshot.restore(snapshot, contract, target, imports())
                    assertEquals(expected, copy.resume())
                    assertEquals(fuel, target.fuel)
                    assertContentEquals(reference.memory.borrowBytes(), copy.memory.borrowBytes())
                    assertEquals(reference.effects, copy.effects)
                    if (aot) assertTrue(target.compiledStats()!!.entries > 0)
                    target.cancel()
                }
                store.cancel()
            }
            reference.store.cancel()
        }
    }

    @Test
    fun evictionAllowsRearmingBeforeOrAfterAnotherVmCall(): Unit = runBlocking {
        for (immediate in listOf(false, true)) {
            val guest = instance(artifact = null)
            val reference = instance(artifact = null)
            val store = guest.store
            suspend fun compare(n: Int) {
                assertEquals(reference.invoke("nested", i32(n)), guest.invoke("nested", i32(n)))
                assertEquals(reference.store.fuel, store.fuel)
                assertEquals(reference.effects, guest.effects)
            }
            try {
                assertTrue(store.installJvmLoop(contract, loop, path, 1, cache))
                compare(11)
                val entries = store.compiledStats()!!.entries
                assertTrue(entries > 0)
                assertFalse(store.installJvmLoop(contract, loop, path, 1, cache))
                cache.clear()
                if (!immediate) {
                    compare(9)
                    assertEquals(entries, store.compiledStats()!!.entries)
                    val refused = store.compiledStats()!!.refused
                    compare(13)
                    assertEquals(refused, store.compiledStats()!!.refused)
                }
                assertTrue(store.installJvmLoop(contract, loop, path, 1, cache))
                compare(15)
                assertTrue(store.compiledStats()!!.entries > entries)
            } finally {
                cache.clear()
                store.cancel()
                reference.store.cancel()
            }
        }
    }

    @Test
    fun trapsReenterAtTheUnpaidAccessWithPrecedingWritesVisible(): Unit = runBlocking {
        val slow = instance(settings.copy(instructionCosts = InstructionCostTable { 1L }), null)
        val fast = instance(artifact = null)
        assertTrue(fast.store.installJvmLoop(contract, loop, path, 1, cache))
        suspend fun trap(guest: Instance) = assertFailsWith<WasmTrap> {
            guest.invoke("loop", i32(65527, 65535, 7))
        }
        assertEquals(trap(slow).guestStack, trap(fast).guestStack)
        assertEquals(slow.effects, fast.effects)
        assertEquals(slow.store.fuel, fast.store.fuel)
        assertContentEquals(slow.memory.borrowBytes(), fast.memory.borrowBytes())
        assertEquals(1L, fast.store.compiledStats()!!.exits)
        fast.store.cancel()
        slow.store.cancel()
    }

    @Test
    fun observedRefusedMismatchedAndEvictedCodeRemainInTheVM(): Unit = runBlocking {
        for (config in listOf(settings.copy(listener = object : ExecutionListener {}),
            settings.copy(instructionCosts = InstructionCostTable { 1L }))) {
            val store = Store(config)
            assertFalse(store.installJvmLoop(contract, loop, path, 1, cache))
            store.cancel()
        }
        val slow = instance(artifact = null)
        val result = slow.invoke("nested", i32(9))
        val next = slow.invoke("nested", i32(11))
        for (mode in 0..3) {
            val guest = instance(artifact = null)
            val store = guest.store
            assertFalse(store.installJvmLoop(contract, loop, listOf(1), 1, cache))
            var attempts = 0
            val armed = when (mode) {
                0 -> store.installJvmLoop(contract, loop, path, 1, SharedCodeCache(1))
                1 -> store.installHotLoop(contract, loop, path, 1, JvmGenerator(true).spec) {
                    attempts++
                    Optimized.artifact
                }
                2 -> store.installJvmLoop(contract, loop, path, 1, cache)
                else -> store.installJvmLoop(Module.decode(contractBytes), loop, path, 1, cache)
            }
            assertTrue(armed)
            assertEquals(result, guest.invoke("nested", i32(9)))
            cache.clear()
            assertEquals(next, guest.invoke("nested", i32(11)))
            assertEquals(if (mode == 2) 1L else 0L, store.compiledStats()!!.entries)
            assertEquals(if (mode == 1) 1 else 0, attempts)
            assertEquals(slow.store.fuel, store.fuel)
            assertContentEquals(slow.memory.borrowBytes(), guest.memory.borrowBytes())
            store.cancel()
        }
        slow.store.cancel()
    }
}
