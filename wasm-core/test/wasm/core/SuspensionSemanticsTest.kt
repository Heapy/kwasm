package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.CatchClause
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Nop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Instr.TryTable
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class SuspensionSemanticsTest {
    @Test
    fun allEntryPointsRejectReentryWithoutDisturbingTheCaller(): Unit = runBlocking {
        val type = FuncType(emptyList(), emptyList())
        val module = validatedModule {
            types += type
            imports += Import("host", "function", ImportDesc.Function(0))
            exports += Export("host", ExportDesc.Function(0))
            startFunction = 0
        }
        val store = Store()
        val other = Instance(constantModule())
        lateinit var instance: Instance
        var calls = 0
        val host = HostImport(type) {
            calls++
            check(calls == 1)
            val export = checkNotNull(instance.exportedFunction("host"))
            assertFailsWith<IllegalStateException> { instance.runStart() }
            assertFailsWith<IllegalStateException> { instance.invoke("host") }
            assertFailsWith<IllegalStateException> { export.invoke() }
            assertFailsWith<IllegalStateException> { instance.resume() }
            assertFailsWith<IllegalStateException> { runBlocking { export.invoke() } }
            assertEquals(listOf(Value.I32(7)), other.invoke("value"))
            assertEquals(StoreStatus.InHostImport, store.status.value)
            emptyList()
        }
        instance = Instance(store, module, ResolvedImports(functions = listOf(host)))
        withTimeout(5_000) { instance.runStart() }
        assertEquals(1, calls)
        assertEquals(StoreStatus.Idle, store.status.value)
    }

    @Test
    fun newerPausesAndIndependentCancellationSignalsSurviveResume() {
        val store = Store()
        val signals = store.controller.signals
        assertTrue(!signals.pending)
        val first = store.requestPause()
        val second = store.requestPause()
        signals.invocationCancelled = true
        first.resume()
        assertTrue(signals.pending && signals.pause && signals.invocationCancelled)
        second.resume()
        assertTrue(signals.pending && !signals.pause && signals.invocationCancelled)
        signals.invocationCancelled = false
        assertTrue(!signals.pending)
        val third = store.requestPause()
        store.cancel()
        third.resume()
        signals.invocationCancelled = false
        assertTrue(signals.pending && !signals.pause && signals.storeCancelled)
    }

    @Test
    fun freshCallsResetTheCountdownAndCanStillPauseAtEntry(): Unit = runBlocking {
        for (observed in listOf(false, true)) {
            var entries = 0
            val listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    entries++
                }
            }
            val store = Store(StoreConfig(checkpointInterval = 17, listener = if (observed) listener else null))
            val guest = Instance(store, constantModule(), ResolvedImports())
            val result = listOf(Value.I32(7))
            assertEquals(result, guest.invoke("value"))
            assertEquals(16, store.meter.remaining)
            val pause = store.requestPause()
            val second = async { guest.invoke("value") }
            try {
                withTimeout(5_000) {
                    pause.awaitPaused()
                    assertEquals(17, store.meter.remaining)
                    assertEquals(if (observed) 2 else 0, entries)
                    pause.resume()
                    assertEquals(result, second.await())
                    assertEquals(16, store.meter.remaining)
                }
            } finally {
                second.cancel()
            }
        }
    }

    @Test
    fun aNewHandleCanObserveAnAlreadyParkedGuest(): Unit = runBlocking {
        val store = Store()
        val instance = Instance(store, constantModule(), ResolvedImports())
        val first = store.requestPause()
        val invocation = async { instance.invoke("value") }
        try {
            withTimeout(5_000) {
                first.awaitPaused()
                val newest = store.requestPause()
                newest.awaitPaused()
                first.resume()
                assertEquals(StoreStatus.Paused, store.status.value)
                assertTrue(store.controller.pausePending)
                newest.resume()
                assertEquals(listOf(Value.I32(7)), invocation.await())
                assertTrue(!store.controller.pausePending)
            }
        } finally {
            invocation.cancel()
        }
    }

    @Test
    fun resumingAnOlderPauseCannotLetAHostCallRunPastTheNewerPause(): Unit = runBlocking {
        val store = Store()
        val type = FuncType(emptyList(), listOf(ValType.I32))
        var calls = 0
        val instance = Instance(
            store,
            importedFunctionModule(type),
            ResolvedImports(functions = listOf(HostImport(type) {
                calls++
                listOf(Value.I32(2))
            })),
        )
        val first = store.requestPause()
        val invocation = async { instance.invoke("host") }
        try {
            withTimeout(5_000) {
                first.awaitPaused()
                val second = store.controller.requestPause()
                first.resume()
                yield()
                assertEquals(0, calls)
                assertEquals(StoreStatus.Paused, store.status.value)
                second.awaitPaused()
                second.resume()
                assertEquals(listOf(Value.I32(2)), invocation.await())
                assertEquals(1, calls)
            }
        } finally {
            invocation.cancel()
        }
    }

    @Test
    fun aWithdrawnPauseCannotWaitForAnUnrelatedFutureCheckpoint(): Unit = runBlocking {
        val store = Store()
        val first = store.requestPause()
        first.resume()
        withTimeout(5_000) {
            val failure = assertFailsWith<IllegalStateException> { first.awaitPaused() }
            assertTrue("resumed" in failure.message.orEmpty())
        }
        assertTrue(!store.controller.pausePending)
    }

    @Test
    fun endingTheStoreLifetimeReleasesPendingPauseObservers(): Unit = runBlocking {
        val store = Store()
        val handle = store.requestPause()
        val observer = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<IllegalStateException> { handle.awaitPaused() }
        }
        try {
            store.cancel()
            val failure = withTimeout(5_000) { observer.await() }
            assertTrue("lifetime" in failure.message.orEmpty())
            assertFailsWith<IllegalStateException> { store.requestPause() }
            handle.resume()
            assertTrue(!store.controller.pausePending)
            assertTrue(store.controller.signals.storeCancelled)
        } finally {
            observer.cancel()
        }
    }

    @Test
    fun concurrentPauseUpdatesPreserveCancellationAndReleaseEveryGeneration(): Unit = runBlocking {
        val controller = Store().controller
        val signals = controller.signals
        signals.invocationCancelled = true
        val start = CompletableDeferred<Unit>()
        val writers = List(8) {
            async(Dispatchers.Default) {
                start.await()
                repeat(256) {
                    val previous = controller.requestPause()
                    val current = controller.requestPause()
                    previous.resume()
                    current.resume()
                    previous.resume()
                    assertTrue(signals.invocationCancelled)
                }
            }
        }
        start.complete(Unit)
        writers.forEach { it.await() }
        assertTrue(!controller.pausePending)
        signals.invocationCancelled = false
        assertTrue(!signals.pending)
    }

    @Test
    fun callerCancellationIsObservedAtEveryCheckpointClass(): Unit = runBlocking {
        assertCancellationAtNextCheckpoint(
            checkpointClass = "function call",
            checkpointInterval = Int.MAX_VALUE,
            module = validatedModule {
                types += FuncType(emptyList(), emptyList())
                functions += Function(0, emptyList(), listOf(Call(1)))
                functions += Function(0, emptyList(), emptyList())
                exports += Export("run", ExportDesc.Function(0))
            },
        )
        assertCancellationAtNextCheckpoint(
            checkpointClass = "loop back-edge",
            checkpointInterval = Int.MAX_VALUE,
            module = validatedModule {
                types += FuncType(emptyList(), emptyList())
                functions += Function(
                    0,
                    emptyList(),
                    listOf(Loop(BlockType.Empty, listOf(Br(0)))),
                )
                exports += Export("run", ExportDesc.Function(0))
            },
        )
        assertCancellationAtNextCheckpoint(
            checkpointClass = "straight-line interval",
            checkpointInterval = 2,
            module = validatedModule {
                types += FuncType(emptyList(), emptyList())
                functions += Function(0, emptyList(), listOf(Nop, Nop))
                exports += Export("run", ExportDesc.Function(0))
            },
        )
    }

    @Test
    fun withTimeoutCancelsDeepRecursionAndPoisonsTheStore(): Unit = runBlocking {
        val store = Store()
        val instance = Instance(store, fibModule(), ResolvedImports())

        assertFailsWith<TimeoutCancellationException> {
            withTimeout(50) { instance.invoke("fib", listOf(Value.I32(40))) }
        }
        assertTrue(store.poisoned, "deep-recursion cancellation must poison the store")
        assertEquals(StoreStatus.Poisoned, store.status.value)
        assertFailsWith<PoisonedStoreException> {
            instance.invoke("fib", listOf(Value.I32(1)))
        }
    }

    @Test
    fun cancellationWhileParkedWaitingForFuelPoisonsTheStore(): Unit = runBlocking {
        val store = Store(
            StoreConfig(
                fuelEnabled = true,
                initialFuel = 0,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ),
        )
        val instance = Instance(store, constantModule(), ResolvedImports())

        val invocation = async { instance.invoke("value") }
        store.status.first { it == StoreStatus.WaitingForFuel }
        invocation.cancel(CancellationException("cancelled while waiting for fuel"))

        assertFailsWith<CancellationException> { invocation.await() }
        assertTrue(store.poisoned, "fuel-parked cancellation must poison the store")
        assertEquals(StoreStatus.Poisoned, store.status.value)
        assertFailsWith<PoisonedStoreException> { instance.invoke("value") }
    }

    @Test
    fun cancellationWhileExplicitlyPausedPoisonsTheStore(): Unit = runBlocking {
        val store = Store()
        val instance = Instance(store, constantModule(), ResolvedImports())
        val pause = store.requestPause()
        val invocation = async { instance.invoke("value") }

        pause.awaitPaused()
        assertEquals(StoreStatus.Paused, store.status.value)
        invocation.cancel(CancellationException("cancelled while paused"))

        assertFailsWith<CancellationException> { invocation.await() }
        assertTrue(store.poisoned, "pause-parked cancellation must poison the store")
        assertEquals(StoreStatus.Poisoned, store.status.value)
        assertFailsWith<PoisonedStoreException> { instance.invoke("value") }
    }

    @Test
    fun cancellationWhileParkedInHostImportPoisonsTheStore(): Unit = runBlocking {
        val gate = CompletableDeferred<Int>()
        val type = FuncType(emptyList(), listOf(ValType.I32))
        val store = Store()
        val instance = Instance(
            store,
            importedFunctionModule(type),
            ResolvedImports(
                functions = listOf(
                    HostImport(type) {
                        listOf(Value.I32(gate.await()))
                    },
                ),
            ),
        )

        val invocation = async { instance.invoke("host") }
        store.status.first { it == StoreStatus.InHostImport }
        invocation.cancel(CancellationException("cancelled inside a suspended host import"))

        assertFailsWith<CancellationException> { invocation.await() }
        assertTrue(
            store.poisoned,
            "cancellation inside a parked host import must poison the store",
        )
        assertEquals(StoreStatus.Poisoned, store.status.value)
        assertFailsWith<PoisonedStoreException> { instance.invoke("host") }
    }

    @Test
    fun cancellingTheStoreWakesDirectInvocationsWaitingForFuel(): Unit = runBlocking {
        val store = Store(
            StoreConfig(
                fuelEnabled = true,
                initialFuel = 0,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ),
        )
        val instance = Instance(store, constantModule(), ResolvedImports())
        assertLifetimeCancellation(store, StoreStatus.WaitingForFuel, store::cancel) {
            instance.invoke("value")
        }
    }

    @Test
    fun cancellingTheStoreParentWakesAnUnrelatedPausedCaller(): Unit = runBlocking {
        val parent = Job()
        val store = Store(parentContext = parent)
        val instance = Instance(store, constantModule(), ResolvedImports())
        store.requestPause()
        assertLifetimeCancellation(store, StoreStatus.Paused, { parent.cancel() }) {
            instance.invoke("value")
        }
    }

    @Test
    fun cancellingTheStoreStopsASuspendedHostImportAndRunsCleanup(): Unit = runBlocking {
        val store = Store()
        val type = FuncType(emptyList(), listOf(ValType.I32))
        val cleanup = CompletableDeferred<Unit>()
        val instance = Instance(
            store,
            importedFunctionModule(type),
            ResolvedImports(
                functions = listOf(
                    HostImport(type) {
                        try {
                            awaitCancellation()
                        } finally {
                            cleanup.complete(Unit)
                        }
                    },
                ),
            ),
        )
        assertLifetimeCancellation(store, StoreStatus.InHostImport, store::cancel) {
            instance.invoke("host")
        }
        assertTrue(cleanup.isCompleted)
        assertEquals(null, store.pendingImport)
    }

    @Test
    fun aHostThatCancelsBeforeReturningCannotCompleteTheInvocation(): Unit = runBlocking {
        for (cancelStore in listOf(false, true)) {
            val store = Store()
            val type = FuncType(emptyList(), listOf(ValType.I32))
            val instance = Instance(
                store,
                importedFunctionModule(type),
                ResolvedImports(
                    functions = listOf(
                        HostImport(type) {
                            if (cancelStore) store.cancel() else currentCoroutineContext()[Job]!!.cancel()
                            listOf(Value.I32(1))
                        },
                    ),
                ),
            )
            assertFailsWith<CancellationException> { instance.invoke("host") }
            currentCoroutineContext().ensureActive()
            assertTrue(store.poisoned)
            assertEquals(null, store.pendingImport)
        }
    }

    @Test
    fun cancellationAtTheLastGuestReturnStillPoisonsTheStore(): Unit = runBlocking {
        val listener = object : ExecutionListener {
            override fun onCallFinished(instance: Instance, functionIndex: Int, results: List<Value>) {
                instance.store.cancel()
            }
        }
        val store = Store(StoreConfig(listener = listener))
        val instance = Instance(store, constantModule(), ResolvedImports())
        assertFailsWith<CancellationException> { instance.invoke("value") }
        assertTrue(store.poisoned)
        currentCoroutineContext().ensureActive()
    }

    @Test
    fun cancellationAtHostEntryPreventsSynchronousSideEffects(): Unit = runBlocking {
        val listener = object : ExecutionListener {
            override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
                instance.store.cancel()
            }
        }
        val store = Store(StoreConfig(listener = listener))
        val type = FuncType(emptyList(), listOf(ValType.I32))
        var calls = 0
        val instance = Instance(
            store,
            importedFunctionModule(type),
            ResolvedImports(functions = listOf(HostImport(type) {
                calls++
                listOf(Value.I32(1))
            })),
        )
        assertFailsWith<CancellationException> { instance.invoke("host") }
        assertEquals(0, calls)
        assertTrue(store.poisoned)
        currentCoroutineContext().ensureActive()
    }

    private suspend fun assertLifetimeCancellation(
        store: Store,
        parked: StoreStatus,
        cancelLifetime: () -> Unit,
        invoke: suspend () -> List<Value>,
    ) = coroutineScope {
        val caller = async {
            assertFailsWith<CancellationException> { invoke() }
            // The caller belongs to a different job and must be able to continue.
            currentCoroutineContext().ensureActive()
            42
        }
        try {
            withTimeout(5_000) {
                store.status.first { it == parked }
                withContext(Dispatchers.Default) { cancelLifetime() }
                assertEquals(42, caller.await())
            }
            assertEquals(StoreStatus.Poisoned, store.status.value)
            assertFailsWith<PoisonedStoreException> { invoke() }
        } finally {
            caller.cancel()
        }
        Unit
    }

    @Test
    fun cancellationBypassesGuestCatchAllHandlers(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            functions += Function(
                0,
                emptyList(),
                listOf(
                    TryTable(
                        blockType = BlockType.Empty,
                        catches = listOf(CatchClause.All(depth = 0, withReference = false)),
                        body = listOf(Loop(BlockType.Empty, listOf(Br(0)))),
                    ),
                ),
            )
            exports += Export("spin", ExportDesc.Function(0))
        }
        val store = Store(StoreConfig(checkpointInterval = 1))
        val instance = Instance(store, module, ResolvedImports())

        assertFailsWith<TimeoutCancellationException> {
            withTimeout(50) { instance.invoke("spin") }
        }
        assertTrue(store.poisoned, "cancellation must bypass guest catch_all handlers")
        assertEquals(StoreStatus.Poisoned, store.status.value)
    }

    private suspend fun assertCancellationAtNextCheckpoint(
        checkpointClass: String,
        checkpointInterval: Int,
        module: Module,
    ): Unit = coroutineScope {
        var observedCheckpoints = 0
        lateinit var invocation: Deferred<List<Value>>
        val store = Store(
            StoreConfig(
                checkpointInterval = checkpointInterval,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        observedCheckpoints += 1
                        if (observedCheckpoints == 1) {
                            invocation.cancel(
                                CancellationException(
                                    "cancel before $checkpointClass checkpoint",
                                ),
                            )
                        }
                    }
                },
            ),
        )
        val instance = Instance(store, module, ResolvedImports())
        invocation = async(start = CoroutineStart.LAZY) {
            instance.invoke("run")
        }

        invocation.start()
        assertFailsWith<CancellationException> {
            invocation.await()
        }
        assertEquals(
            1,
            observedCheckpoints,
            "cancellation should abort before notifying the $checkpointClass checkpoint",
        )
        assertTrue(store.poisoned, "$checkpointClass cancellation must poison the store")
        assertEquals(StoreStatus.Poisoned, store.status.value)
    }

    private fun fibModule(): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        functions += Function(
            typeIndex = 0,
            locals = emptyList(),
            body = listOf(
                LocalGet(0),
                I32Const(2),
                Numeric(0x48),
                If(
                    BlockType.Single(ValType.I32),
                    thenBody = listOf(LocalGet(0)),
                    elseBody = listOf(
                        LocalGet(0),
                        I32Const(1),
                        Numeric(0x6B),
                        Call(0),
                        LocalGet(0),
                        I32Const(2),
                        Numeric(0x6B),
                        Call(0),
                        Numeric(0x6A),
                    ),
                ),
            ),
        )
        exports += Export("fib", ExportDesc.Function(0))
    }

    @Test
    fun completionReleasesTheGateBeforeReturningToAnInlineCaller(): Unit = runBlocking {
        // Force one dispatched start. Resume the caller synchronously when the
        // guest returns, while the last gated continuation is still unwinding.
        var first: (() -> Unit)? = null
        val dispatcher = object : ContinuationInterceptor {
            override val key = ContinuationInterceptor
            override fun <T> interceptContinuation(continuation: Continuation<T>) =
                object : Continuation<T> by continuation {
                    override fun resumeWith(result: Result<T>) {
                        if (first == null) first = { continuation.resumeWith(result) }
                        else continuation.resumeWith(result)
                    }
                }
        }
        val guest = Instance(constantModule())
        try {
            val caller = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                val result = guest.invoke("value")
                assertEquals(StoreStatus.Idle, guest.store.status.value)
                assertEquals(null, guest.store.executionProfile())
                assertEquals(result, guest.invoke("value"))
                assertEquals(null, guest.store.compiledStats())
            }
            assertTrue(!caller.isCompleted)
            checkNotNull(first).invoke()
            withTimeout(5_000) { caller.await() }
        } finally {
            guest.store.cancel()
        }
    }

    private fun constantModule(): Module = validatedModule {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(0, emptyList(), listOf(I32Const(7)))
        exports += Export("value", ExportDesc.Function(0))
    }

    private fun importedFunctionModule(type: FuncType): Module = validatedModule {
        types += type
        imports += Import("host", "function", ImportDesc.Function(0))
        exports += Export("host", ExportDesc.Function(0))
    }
}
