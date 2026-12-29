package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.StringLoop
import io.heapy.kwasm.fixtures.StringsInline
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.*

class ManagedRecoveryTest {
    private val config = settings.copy(fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend)
    private val args = i32(0, 1, 97, 4)

    private suspend fun coldResume(snapshot: ByteArray, result: List<Value>, fuel: Long, extra: Long = 0L) {
        val target = Store(config)
        try {
            val guest = KwasmSnapshot.restore(snapshot, strings, target)
            if (extra != 0L) target.addFuel(extra)
            assertEquals(result, guest.resume())
            assertEquals(fuel, target.fuel)
            assertNull(target.compiledStats())
        } finally {
            target.cancel()
        }
    }

    private suspend fun prefix(
        artifact: CompiledModule?, name: String, parameters: List<Value>, expected: List<Value>, end: Long,
        fuel: Long,
    ): ByteArray = coroutineScope {
        val store = Store(config.copy(initialFuel = fuel, listener = if (artifact == null) StepInterpreter else null))
        try {
            val guest = store.linkStrings(artifact)
            val task = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke(name, parameters) }
            assertFalse(task.isCompleted, "ran past fuel $fuel")
            store.awaitSnapshotCapturable()
            assertEquals(StoreStatus.WaitingForFuel, store.status.value)
            val bytes = KwasmSnapshot.capture(guest)
            store.compiledStats()?.managed?.let { assertEquals(0, it.retained) }
            store.addFuel(end - fuel)
            assertEquals(expected, task.await())
            assertEquals(0L, store.fuel)
            if (artifact != null && fuel % 17 == 0L) coldResume(bytes, expected, 0, end - fuel)
            bytes
        } finally {
            store.cancel()
        }
    }

    @Test
    fun liveStackAndCyclesAtEveryFuelPrefix(): Unit = runBlocking {
        withTimeout(120_000) {
            val artifacts = managedVariants(StringsInline.artifact)
            for ((name, parameters) in listOf("compare" to args, "ring" to i32(5), "find" to i32(0, 2, -1))) {
                val control = Store(config.copy(listener = StepInterpreter))
                val expected = control.linkStrings(null).invoke(name, parameters)
                val end = config.initialFuel - control.fuel
                control.cancel()
                for (fuel in 0L until end) {
                    val reference = prefix(null, name, parameters, expected, end, fuel)
                    for (artifact in artifacts) {
                        val bytes = prefix(artifact, name, parameters, expected, end, fuel)
                        assertContentEquals(reference, bytes, "$name fuel=$fuel ${artifact.id.spec}")
                    }
                }
            }
        }
    }

    @Test
    fun pauseAndCancellationAtEveryGuardedCallAndLoopPoll(): Unit = runBlocking {
        withTimeout(60_000) {
            val slow = Store(settings.copy(listener = StepInterpreter))
            val expected = slow.linkStrings(null).invoke("compare", args)
            val fuel = slow.fuel
            slow.cancel()
            for (artifact in managedVariants(StringLoop.artifact)) for (call in listOf(true, false)) {
                val count = if (call) 8 else 3
                for (at in 1..count) {
                    for (cancel in listOf(false, true)) {
                        val store = Store(config)
                        try {
                            val guest = store.linkStrings(artifact)
                            var seen = 0
                            lateinit var pause: PauseHandle
                            val hook: () -> Unit = {
                                if (++seen == at) {
                                    if (cancel) store.cancel() else pause = store.requestPause()
                                }
                            }
                            if (call) store.observeCompiledCalls(hook) else store.observeCompiledBackedges(hook)
                            val task = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("compare", args) }
                            if (cancel) {
                                assertFailsWith<CancellationException> { task.await() }
                                assertEquals(at, seen, "call=$call cancel=$cancel")
                                assertTrue(store.poisoned)
                            } else {
                                if (task.isCompleted) fail("missing compiled checkpoint $call/$at ${store.compiledStats()}")
                                store.awaitSnapshotCapturable()
                                assertEquals(at, seen, "call=$call cancel=$cancel")
                                pause.awaitPaused()
                                assertEquals(0, store.compiledStats()!!.managed!!.retained)
                                val bytes = KwasmSnapshot.capture(guest)
                                pause.resume()
                                assertEquals(expected, task.await())
                                assertEquals(fuel, store.fuel)
                                coldResume(bytes, expected, fuel)
                            }
                        } finally {
                            store.cancel()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun suspendedTypedImportLeavesItsArgumentsAndLivePrefixForReplay(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (type (func (param externref i32) (result i32)))
              (import "env" "read" (func (type 0)))
              (elem declare func 0)
              (func (export "test") (param (ref null 0)) (result i32 i32)
                i32.const 77 ref.null extern i32.const 4 local.get 0 call_ref 0))
        """))
        val artifact = module.registerArtifact(listOf(CompilationSite(1)))
        val images = mutableListOf<ByteArray>()
        for (fast in listOf(false, true)) {
            val store = Store(config.copy(listener = if (fast) null else StepInterpreter))
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val imports = ResolvedImports(functions = listOf(HostImport(module.functionType(0), HostFunction { values ->
                calls++
                assertEquals(listOf(Value.NULL_EXTERN, Value.I32(4)), values)
                gate.await()
                i32(27)
            })))
            try {
                if (fast) {
                    assertTrue(store.installCompiledModule(module, artifact, artifact.id.spec))
                    store.enableRegionProfiling(module)
                }
                val guest = Instance.instantiate(store, module, imports)
                val run = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("test", listOf(Value.Ref.Func(0, guest))) }
                assertFalse(run.isCompleted)
                withTimeout(5_000) { store.awaitSnapshotCapturable() }
                assertEquals(StoreStatus.InHostImport, store.status.value)
                if (fast) {
                    val stats = assertNotNull(store.compiledStats()!!.managed)
                    assertEquals(1L, stats.targetMisses)
                    assertEquals(0, stats.retained)
                }
                images += KwasmSnapshot.capture(guest)
                gate.complete(Unit)
                assertEquals(i32(77, 27), run.await())
                assertEquals(1, calls)
                val target = Store(config)
                try {
                    val copy = KwasmSnapshot.restore(images.last(), module, target, imports)
                    assertEquals(i32(77, 27), copy.resume())
                    assertEquals(store.fuel, target.fuel)
                    assertEquals(2, calls)
                } finally {
                    target.cancel()
                }
            } finally {
                store.cancel()
            }
        }
        assertContentEquals(images.first(), images.last())
    }

    @Test
    fun repeatedGraphsAcrossTwoStoresLeaveNoScratchRoots(): Unit = runBlocking {
        for (artifact in managedVariants(StringsInline.artifact)) {
            val stores = List(2) { Store(config.copy(initialFuel = 10_000_000)) }
            try {
                val guests = stores.map { it.linkStrings(artifact) }
                repeat(256) { i ->
                    val guest = guests[i and 1]
                    assertEquals(i32(1, 123), guest.invoke("ring", i32(2)))
                    assertEquals(i32(1), guest.invoke("compare", i32(i and 1, (i + 1) and 1, 97, 2)))
                }
                for (store in stores) {
                    val stats = store.gcHeapStats()
                    assertEquals(0L, stats.liveBytes)
                    assertTrue(stats.allocatedObjects > 1024)
                    assertEquals(0, store.compiledStats()!!.managed!!.retained)
                    assertTrue(store.compiledStats()!!.instructions > 0)
                }
            } finally {
                stores.forEach { it.cancel() }
            }
        }
    }
}
