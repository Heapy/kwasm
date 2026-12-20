package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.recursive
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RegisterFuelTest {
    private val unitCosts = InstructionCostTable { 1L }
    private val countdown = module(parameters = 1, body = listOf(
        Loop(BlockType.Empty, listOf(LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0))),
        LocalGet(0),
    ))

    private val mixed = validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I64))
        types += FuncType(listOf(ValType.I64), listOf(ValType.I64))
        functions += Function(0, emptyList(), listOf(
            I64Const(1),
            Loop(BlockType.TypeIndex(1), listOf(
                I64Const(0x1_0000_0001), Numeric(0x7c),
                LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0),
                BrTable(intArrayOf(1), 0),
            )),
        ))
    }

    private data class Result(
        val values: List<Value>? = null,
        val trap: TrapKind? = null,
        val trace: List<GuestStackFrame>? = null,
    )

    private suspend fun Instance.run(args: List<Value>): Result = try {
        Result(values = invokeFunction(0, args))
    } catch (trap: WasmTrap) {
        Result(trap = trap.kind, trace = trap.guestStack)
    }

    @Test
    fun registerCheckpointsSeeRefillsAndNeverSpendTheSameBalanceTwice() {
        val config = StoreConfig(fuelEnabled = true, initialFuel = 25, checkpointInterval = 10)
        val controller = StoreController(config.initialFuel)
        val meter = ExecutionMeter(config, controller)
        fun advance(cost: Int, required: Int = 0): Int =
            meter.tryRegisterCheckpoint(config.checkpointInterval - meter.remaining + cost, required)

        meter.renew()
        assertEquals(0, advance(7))
        assertEquals(0, advance(7))
        assertEquals(4, advance(5))
        // Exactly enough to reach the next poll requires replay. No charge on a miss.
        assertEquals(-1, advance(3, required = 3))
        assertEquals(6, meter.remaining)
        assertEquals(6L, meter.fuel)
        assertEquals(25L, controller.fuel.value)

        controller.addFuel(25)
        assertEquals(0, advance(4, required = 3))
        assertEquals(0, advance(3))
        meter.remaining -= 2
        meter.publish()
        assertEquals(22L, controller.fuel.value)
        assertEquals(22L, meter.fuel)
        assertEquals(0, advance(7))
        assertEquals(4, advance(9, required = 5))
        meter.publish()
        assertEquals(6L, controller.fuel.value)
    }

    @Test
    fun registerCheckpointsRespectRestoredLimitsAndFullWidthBalances() {
        val config = StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE, checkpointInterval = Int.MAX_VALUE)
        val controller = StoreController(config.initialFuel)
        val meter = ExecutionMeter(config, controller)
        meter.renew()
        val cost = Int.MAX_VALUE - 1
        repeat(4) { assertEquals(0, meter.tryRegisterCheckpoint(cost, cost)) }
        assertEquals(Long.MAX_VALUE - 4L * cost, meter.fuel)

        controller.restoreFuel(Long.MAX_VALUE, 4)
        meter.restore(countdown = 7, balance = 4)
        assertEquals(-1, meter.tryRegisterCheckpoint(cost, required = 1))
        assertEquals(4L, meter.fuel)
        assertEquals(cost, meter.tryRegisterCheckpoint(cost, required = 0))
        meter.publish()
        assertEquals(1L, controller.fuel.value)
    }

    @Test
    fun everyFuelBoundaryMatchesTheUnpaidPcAndEntireCallChain(): Unit = runBlocking {
        val programs = listOf(
            countdown to listOf(Value.I32(12)),
            mixed to listOf(Value.I32(9)),
            recursive() to listOf(Value.I32(6), Value.I32(12)),
            recursive(trap = true) to listOf(Value.I32(4), Value.I32(-10)),
        )
        for ((module, args) in programs) {
            val config = StoreConfig(fuelEnabled = true, initialFuel = 10_000, instructionCosts = unitCosts)
            val reference = instance(module, config)
            reference.run(args)
            val cost = config.initialFuel - reference.store.fuel
            for (interval in listOf(17, 127, Int.MAX_VALUE)) for (balance in 0L..cost + 1) {
                val scalar = config.copy(initialFuel = balance, checkpointInterval = interval)
                val context = "args=$args interval=$interval balance=$balance cost=$cost"
                val expected = instance(module, scalar)
                val guest = instance(module, scalar.copy(instructionCosts = null))
                assertEquals(expected.run(args), guest.run(args), context)
                assertEquals(expected.store.fuel, guest.store.fuel, context)
                if (balance > cost && interval > cost) assertTrue(guest.store.code.registers.programs > 0, context)
            }
        }
    }

    @Test
    fun repeatedRefillsPreserveLoopArgumentsAndTheOuterStackAfterRestore(): Unit = runBlocking {
        withTimeout(10_000) {
            val delta = 0x1_0000_0001L
            val program = validatedModule {
                types += FuncType(listOf(ValType.I32), listOf(ValType.I32, ValType.I64))
                types += FuncType(listOf(ValType.I64), listOf(ValType.I64))
                functions += Function(0, emptyList(), listOf(
                    I32Const(77), I64Const(1),
                    Loop(BlockType.TypeIndex(1), listOf(
                        I64Const(delta), Numeric(0x7c),
                        LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
                    )),
                ))
            }
            val config = StoreConfig(
                fuelEnabled = true, initialFuel = 54, checkpointInterval = 64,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            )
            fun values(count: Int) = listOf(Value.I32(77), Value.I64(1 + count * delta))
            suspend fun Instance.paused(completed: Int): RuntimeStoreSnapshot {
                store.awaitSnapshotCapturable()
                assertEquals(StoreStatus.WaitingForFuel, store.status.value)
                val snapshot = store.captureSnapshotState(this)
                assertEquals(0L, snapshot.fuel)
                val frame = snapshot.frames.single()
                assertEquals(2, frame.controls.last().pc)
                assertEquals(listOf(Value.I32(80 - completed)), frame.locals())
                assertEquals(values(completed + 1), snapshot.valueStack())
                return snapshot
            }
            val guest = instance(program, config)
            val pending = async { guest.invokeFunction(0, listOf(Value.I32(80))) }
            val restored = instance(program, config)
            restored.store.restoreSnapshotState(restored, guest.paused(7))
            assertEquals(0, restored.store.code.registers.usedWords)
            restored.store.addFuel(70)
            val resumed = async { restored.resume() }
            guest.store.addFuel(70)
            // Let both continuations consume the refill before checking for another pause.
            for (vm in listOf(guest, restored)) {
                vm.store.controller.fuel.first { it == 0L }
                vm.paused(17)
                vm.store.addFuel(3L + 7 * 80 - config.initialFuel - 70)
            }
            assertEquals(values(80), pending.await())
            assertEquals(values(80), resumed.await())
            // The original store has the function and the re-entered loop. Restore only needs the loop.
            assertEquals(2, guest.store.code.registers.programs)
            assertEquals(1, restored.store.code.registers.programs)
            assertEquals(0L, guest.store.fuel)
            assertEquals(0L, restored.store.fuel)
            guest.store.cancel()
            restored.store.cancel()
        }
    }

    @Test
    fun nestedLoopsCanReenterIndependentlyAfterRestore(): Unit = runBlocking {
        withTimeout(10_000) {
            val program = module(parameters = 1, locals = 1, body = listOf(
                Loop(BlockType.Empty, listOf(
                    I32Const(3), LocalSet(1),
                    Loop(BlockType.Empty, listOf(
                        LocalGet(1), I32Const(1), Numeric(0x6b), LocalTee(1), BrIf(0),
                    )),
                    LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
                )),
                LocalGet(0),
            ))
            // Three full outer iterations, then pause just before the inner subtraction.
            val config = StoreConfig(
                fuelEnabled = true, initialFuel = 1L + 3 * 23 + 5, checkpointInterval = 64,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            )
            val guest = instance(program, config)
            val call = async { guest.invokeFunction(0, listOf(Value.I32(50))) }
            guest.store.awaitSnapshotCapturable()
            val snapshot = guest.store.captureSnapshotState(guest)
            assertEquals(3, snapshot.frames.single().controls.size)
            assertEquals(listOf(Value.I32(3), Value.I32(1)), snapshot.valueStack())
            val remaining = 2L + 50 * 23 - config.initialFuel
            for (custom in listOf(false, true)) {
                val restored = instance(program, config.copy(instructionCosts = if (custom) unitCosts else null))
                restored.store.restoreSnapshotState(restored, snapshot)
                restored.store.addFuel(remaining)
                assertEquals(listOf(Value.I32(0)), restored.resume())
                assertEquals(0L, restored.store.fuel)
                assertEquals(if (custom) 0 else 2, restored.store.code.registers.programs)
                restored.store.cancel()
            }
            guest.store.addFuel(remaining)
            assertEquals(listOf(Value.I32(0)), call.await())
            assertEquals(0L, guest.store.fuel)
            guest.store.cancel()
        }
    }

    @Test
    fun suspendingInALaterSliceKeepsOnlyGuestStateAndResumesAtTheUnpaidInstruction(): Unit = runBlocking {
        withTimeout(10_000) {
            val config = StoreConfig(
                canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 53,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            )
            val args = listOf(Value.I32(13))
            val guest = instance(mixed, config)
            val pending = async { guest.invokeFunction(0, args) }
            guest.store.awaitSnapshotCapturable()
            assertEquals(StoreStatus.WaitingForFuel, guest.store.status.value)
            val snapshot = guest.store.captureSnapshotState(guest)
            assertEquals(0L, snapshot.fuel)
            assertEquals(1, guest.store.code.registers.programs)
            val restored = instance(mixed, config)
            restored.store.restoreSnapshotState(restored, snapshot)
            assertEquals(0, restored.store.code.registers.usedWords)
            val cost = 2L + 13 * 7
            guest.store.addFuel(cost - config.initialFuel)
            restored.store.addFuel(cost - config.initialFuel)
            val expected = listOf(Value.I64(1 + 13 * 0x1_0000_0001L))
            assertEquals(expected, pending.await())
            assertEquals(expected, restored.resume())
            assertEquals(0L, guest.store.fuel)
            assertEquals(0L, restored.store.fuel)
        }
    }
}
