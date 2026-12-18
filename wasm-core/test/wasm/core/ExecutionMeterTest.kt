package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ExecutionMeterTest {
    private val signature = FuncType(emptyList(), emptyList())

    private fun program(body: List<Instr>, imported: Boolean = false): Module = ModuleBuilder().apply {
        types += signature
        if (imported) imports += Import("host", "wait", ImportDesc.Function(0))
        functions += Function(0, listOf(ValType.I32), body)
    }.build(ByteArray(0)).also(ModuleValidator::validate)

    @Test
    fun exhaustionNamesTheUnpaidPcAndKeepsCallersAtTheCallSite(): Unit = runBlocking {
        val module = ModuleBuilder().apply {
            types += signature
            functions += Function(0, emptyList(), listOf(Nop, Nop, Nop))
            functions += Function(0, emptyList(), listOf(Nop, Call(0)))
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            for (fuel in 0L..4L) {
                val store = Store(StoreConfig(fuelEnabled = true, initialFuel = fuel, instructionCosts = costs))
                val instance = Instance(store, module, ResolvedImports())
                val failure = assertFailsWith<OutOfFuel> { instance.invokeFunction(1) }
                val pcs = failure.guestStack.map { it.functionIndex to it.instructionIndex }
                val expected = if (fuel < 2) listOf(1 to fuel.toInt()) else listOf(0 to fuel.toInt() - 2, 1 to 1)
                assertEquals(expected, pcs, "fuel = $fuel")
                assertEquals(0L, store.fuel)
            }
        }
    }

    @Test
    fun anImmediatePauseOnRestoreKeepsTheCountdownInRange(): Unit = runBlocking {
        val module = program(listOf(Nop, Nop))
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            val config = StoreConfig(
                checkpointInterval = 2, fuelEnabled = costs != null, initialFuel = 2, instructionCosts = costs,
            )
            val requested = CompletableDeferred<PauseHandle>()
            val store = Store(config.copy(listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    if (store.meter.remaining == 0 && !requested.isCompleted) requested.complete(store.requestPause())
                }
            }))
            val instance = Instance(store, module, ResolvedImports())
            val original = async { instance.invokeFunction(0) }
            val pause = withTimeout(5_000) { requested.await().also { it.awaitPaused() } }
            var snapshot = try {
                store.captureSnapshotState(instance)
            } finally {
                pause.resume()
            }
            original.await()
            repeat(2) {
                val copy = Instance(Store(config), module, ResolvedImports())
                copy.store.restoreSnapshotState(copy, snapshot)
                val again = copy.store.requestPause()
                val resumed = async { copy.resume() }
                try {
                    withTimeout(5_000) { again.awaitPaused() }
                    snapshot = copy.store.captureSnapshotState(copy)
                    assertEquals(0, snapshot.instructionsUntilCheckpoint)
                } finally {
                    again.resume()
                }
                resumed.await()
                assertEquals(store.fuel, copy.store.fuel)
            }
        }
    }

    @Test
    fun observerSeesOnlyExecutedInstructionsAndUnitCostsKeepTheSameCadence(): Unit = runBlocking {
        val module = program(List(13) { Nop })
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            val observations = mutableListOf<Pair<Int, Long>>()
            val store = Store(StoreConfig(
                fuelEnabled = true, initialFuel = 20, checkpointInterval = 4, instructionCosts = costs,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                        observations += checkNotNull(instructionIndex) to store.fuel
                    }
                },
            ))
            Instance(store, module, ResolvedImports()).invokeFunction(0)
            assertEquals(listOf(0 to 20L, 3 to 17L, 7 to 13L, 11 to 9L), observations)
            assertEquals(7L, store.fuel)
            assertEquals(7L, store.controller.fuel.value)
        }
    }

    private fun storeProgram() = ModuleBuilder().apply {
        types += signature
        memories += Memory(MemoryType(Limits(1u, null)))
        functions += Function(0, emptyList(), listOf(I32Const(0), I32Const(42), Instr.Store(0x36, 2, 0u)))
    }.build(ByteArray(0)).also(ModuleValidator::validate)

    @Test
    fun cancellingFromTheEntryObserverDoesNotStartGuestCode(): Unit = runBlocking {
        val store = Store(StoreConfig(
            fuelEnabled = true, initialFuel = 10,
            listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    store.cancel()
                }
            },
        ))
        val instance = Instance(store, storeProgram(), ResolvedImports())
        assertFailsWith<CancellationException> { instance.invokeFunction(0) }
        assertEquals(10L, store.fuel)
        assertEquals(0, instance.memories.single().loadI32(0))
    }

    @Test
    fun cancellingFromTheObserverLeavesTheUnpaidStoreUntouched(): Unit = runBlocking {
        val module = storeProgram()
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            val store = Store(StoreConfig(
                fuelEnabled = true, initialFuel = 10, instructionCosts = costs, checkpointInterval = 3,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                        if (instructionIndex == 2) store.cancel()
                    }
                },
            ))
            val instance = Instance(store, module, ResolvedImports())
            assertFailsWith<CancellationException> { instance.invokeFunction(0) }
            assertEquals(0, instance.memories.single().loadI32(0))
            assertEquals(8L, store.controller.fuel.value)
            assertEquals(StoreStatus.Poisoned, store.status.value)
        }
    }

    @Test
    fun cancellingFromTheReplayObserverPreventsHostEntryNotification(): Unit = runBlocking {
        val module = program(listOf(Call(0)), imported = true)
        val source = Instance(Store(), module, ResolvedImports(
            functions = listOf(HostImport(signature) { awaitCancellation() }),
        ))
        val invocation = async { source.invokeFunction(1) }
        val snapshot = try {
            withTimeout(5_000) {
                source.store.awaitSnapshotCapturable()
                source.store.captureSnapshotState(source)
            }
        } finally {
            invocation.cancelAndJoin()
            source.store.cancel()
        }
        var entries = 0
        val target = Store(StoreConfig(listener = object : ExecutionListener {
            override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                store.cancel()
            }

            override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
                entries++
            }
        }))
        val instance = Instance(target, module, ResolvedImports(
            functions = listOf(HostImport(signature) { error("cancelled host call ran") }),
        ))
        target.restoreSnapshotState(instance, snapshot)
        target.requestPause()
        assertFailsWith<CancellationException> { instance.resume() }
        assertEquals(0, entries)
    }

    @Test
    fun cancellationBeforeAnInstructionDoesNotSpendItsFuel(): Unit = runBlocking {
        val store = Store(StoreConfig(
            fuelEnabled = true, initialFuel = 10, checkpointInterval = 3,
            listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    if (instructionIndex == 2) throw CancellationException("before the third instruction")
                }
            },
        ))
        val instance = Instance(store, program(List(4) { Nop }), ResolvedImports())
        assertFailsWith<CancellationException> { instance.invokeFunction(0) }
        assertEquals(8L, store.fuel)
        assertEquals(8L, store.controller.fuel.value)
    }

    @Test
    fun controllerPublishesFuelAtPauseAndAtTheChargedHostCall(): Unit = runBlocking {
        val pause = CompletableDeferred<PauseHandle>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = Store(StoreConfig(
            fuelEnabled = true, initialFuel = 10, checkpointInterval = 8,
            listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    if (instructionIndex == 2 && !pause.isCompleted) pause.complete(store.requestPause())
                }
            },
        ))
        val imports = ResolvedImports(functions = listOf(HostImport(signature) {
            entered.complete(Unit)
            release.await()
            emptyList()
        }))
        val instance = Instance(store, program(listOf(Nop, Nop, Call(0), Nop), imported = true), imports)
        val result = async { instance.invokeFunction(1) }
        withTimeout(5_000) {
            val handle = pause.await()
            try {
                store.awaitSnapshotCapturable()
                assertEquals(8L, store.captureSnapshotState(instance).fuel)
                assertEquals(8L, store.controller.fuel.value)
                store.addFuel(2)
            } finally {
                handle.resume()
            }
            try {
                entered.await()
                store.awaitSnapshotCapturable()
                assertEquals(9L, store.captureSnapshotState(instance).fuel)
                assertEquals(9L, store.controller.fuel.value)
            } finally {
                release.complete(Unit)
            }
        }
        result.await()
        assertEquals(8L, store.controller.fuel.value)
    }

    @Test
    fun aRestoredLoopEdgeKeepsTheNextPollAtTheSamePc(): Unit = runBlocking {
        val iteration = listOf(I32Const(1), LocalSet(0), Br(1))
        val loop = Loop(BlockType.Empty, listOf(LocalGet(0), Numeric(0x45), If(BlockType.Empty, iteration, emptyList())))
        val module = program(listOf(loop) + List(8) { Nop })
        for (fuel in listOf(false, true)) {
            val config = StoreConfig(checkpointInterval = 9, fuelEnabled = fuel, initialFuel = 50)
            val requested = CompletableDeferred<PauseHandle>()
            val trace = mutableListOf<Int?>()
            val observer = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    val control = store.stack.frames.last().controls.last()
                    if (!requested.isCompleted && control.kind == ControlKind.Loop) {
                        requested.complete(store.requestPause())
                    } else {
                        trace += instructionIndex
                    }
                }
            }
            val guest = Instance(Store(config.copy(listener = observer)), module, ResolvedImports())
            val result = async { guest.invokeFunction(0) }
            val handle = withTimeout(5_000) { requested.await().also { it.awaitPaused() } }
            val snapshot = try {
                trace.clear()
                guest.store.captureSnapshotState(guest)
            } finally {
                handle.resume()
            }
            result.await()
            val expected = trace.toList()
            trace.clear()
            val target = Instance(Store(config.copy(listener = observer)), module, ResolvedImports())
            target.store.restoreSnapshotState(target, snapshot)
            target.resume()
            assertEquals(expected, trace)
            assertEquals(9, snapshot.instructionsUntilCheckpoint)
            assertEquals(guest.store.fuel, target.store.fuel)
        }
    }
}
