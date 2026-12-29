package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.F32Const
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RegisterLoopTest {
    @Test
    fun aLoopPreservesLowAndHighReferenceSlotsButRejectsReferenceCopies(): Unit = runBlocking {
        val external = RefType(HeapType.Extern, nullable = true)
        val program = validatedModule {
            val signature = listOf(external, ValType.I32)
            types += FuncType(signature, signature)
            val declarations = List(62) { ValType.I32 } + external
            val decrement = listOf(LocalGet(1), I32Const(1), Numeric(0x6b), LocalTee(1), BrIf(0))
            val save = listOf(LocalGet(0), LocalSet(64))
            val read = listOf(LocalGet(64), LocalGet(1))
            functions += Function(0, declarations, save + Loop(BlockType.Empty, decrement) + read)
            functions += Function(0, declarations, listOf(Loop(BlockType.Empty, save + decrement)) + read)
        }
        val marker = Value.Ref.Host(Any())
        for (function in 0..1) {
            val guest = instance(program)
            val values = guest.invokeFunction(function, listOf(marker, Value.I32(17)))
            assertSame(marker, values[0])
            assertEquals(Value.I32(0), values[1])
            assertEquals(if (function == 0) 1 else 0, guest.store.codeCacheStats().registerPrograms)
            guest.store.cancel()
        }
    }

    @Test
    fun retryAfterANestedBranchCannotContinueWithTheBodyOfARecycledBlock(): Unit = runBlocking {
        // The loop pops the inner block, then an ordinary slow arm reuses that
        // control object. The old linear instruction array is no longer valid.
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), emptyList())
            functions += Function(0, emptyList(), listOf(Loop(BlockType.Empty, listOf(
                LocalGet(0), LocalSet(0),
                Instr.Block(BlockType.Empty, listOf(LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(1))),
                I32Const(1), Instr.If(BlockType.Empty, listOf(Instr.Unreachable), emptyList()),
            ))))
        }
        withTimeout(20_000) {
            suspend fun run(stepped: Boolean): Pair<List<GuestStackFrame>, Long> = kotlinx.coroutines.coroutineScope {
                val guest = instance(module, StoreConfig(fuelEnabled = true, initialFuel = 1,
                    listener = if (stepped) StepInterpreter else null, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend))
                val store = guest.store
                try {
                    val task = async { assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, listOf(Value.I32(4))) } }
                    store.awaitSnapshotCapturable()
                    store.addFuel(100)
                    val trap = task.await()
                    assertEquals(TrapKind.UNREACHABLE, trap.kind)
                    if (!stepped) assertEquals(1L, store.code.registers.entries)
                    trap.guestStack to store.fuel
                } finally {
                    store.cancel()
                }
            }
            assertEquals(run(true), run(false))
        }
    }

    private val payload = 0x7fc01234
    private val mixed = validatedModule {
        val pair = listOf(ValType.I64, ValType.F32)
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32, ValType.I64, ValType.I32, ValType.I32))
        types += FuncType(pair, pair)
        functions += Function(0, pair, listOf(
            Instr.RefNull(HeapType.Extern), I64Const(2), F32Const(Float.fromBits(payload)),
            Loop(BlockType.TypeIndex(1), listOf(
                LocalSet(2), I64Const(0x1_0000_0001), Numeric(0x7c), LocalSet(1),
                LocalGet(1), LocalGet(2), LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
            )),
            LocalSet(2), LocalSet(1), Instr.RefIsNull, LocalGet(1), LocalGet(2), Numeric(0xbc), LocalGet(0),
        ))
    }

    @Test
    fun anIsolatedLoopCountsIncomingOperandsOnceAndPreservesTheOuterReference(): Unit = runBlocking {
        val loop = mixed.functions.single().body[3] as Loop
        val plan = assertNotNull(mixed.planRegisterBody(0, loop.body, ControlKind.Loop, null, false, loop.blockType))
        plan.verifyStackMaps(mixed, 0)
        assertEquals(4, plan.peak)
        val config = StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 5))
        val guest = instance(mixed, config)
        val reference = instance(mixed, observed.copy(limits = config.limits))
        for (n in listOf(1, 7, 101)) {
            val args = listOf(Value.I32(n))
            val result = guest.invokeFunction(0, args)
            assertEquals(listOf(Value.I32(1), Value.I64(2 + n * 0x1_0000_0001L), Value.I32(payload), Value.I32(0)), result)
            assertEquals(reference.invokeFunction(0, args), result)
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            assertEquals(1, guest.store.code.registers.programs)
        }
        val limit = ExecutionLimits(maxValueStackSlots = 4)
        val args = listOf(Value.I32(2))
        val expected = assertFailsWith<ExecutionTrap> { instance(mixed, observed.copy(limits = limit)).invokeFunction(0, args) }
        val actual = assertFailsWith<ExecutionTrap> { instance(mixed, config.copy(limits = limit)).invokeFunction(0, args) }
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.guestStack, actual.guestStack)
    }

    @Test
    fun anUnpaidInstructionInsideTheLoopResumesWithTheOriginalPrefix(): Unit = runBlocking {
        withTimeout(10_000) {
            val config = StoreConfig(
                fuelEnabled = true, initialFuel = 52, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            )
            val guest = instance(mixed, config)
            val args = listOf(Value.I32(13))
            val invocation = async { guest.invokeFunction(0, args) }
            guest.store.awaitSnapshotCapturable()
            val saved = guest.store.captureSnapshotState(guest)
            assertEquals(1, guest.store.code.registers.programs)
            assertEquals(4, saved.frames.single().controls.last().pc)
            assertEquals(1, saved.valueStack().size)
            val restored = instance(mixed, config)
            restored.store.restoreSnapshotState(restored, saved)
            val remaining = 4 + 13 * 11 + 7 - config.initialFuel
            guest.store.addFuel(remaining)
            restored.store.addFuel(remaining)
            val expected = instance(mixed, observed).invokeFunction(0, args)
            assertEquals(expected, invocation.await())
            assertEquals(expected, restored.resume())
            assertEquals(0L, guest.store.fuel)
            assertEquals(0L, restored.store.fuel)
        }
    }

    @Test
    fun aSingleResultDoesNotOverwriteTheFirstLocalAndAnOuterExitReplaysItsBranch(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32, ValType.I32), listOf(ValType.I32))
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(
                Instr.RefNull(HeapType.Extern), LocalGet(0),
                Loop(BlockType.TypeIndex(1), listOf(
                    I32Const(1), Numeric(0x6a), LocalTee(0), I32Const(2), Numeric(0x6c), LocalGet(1), BrIf(1),
                )),
                LocalSet(1), Instr.RefIsNull, LocalGet(0), Numeric(0x6a), LocalGet(1), Numeric(0x6a),
            ))
        }
        val guest = instance(module)
        val reference = instance(module, observed)
        for (exit in listOf(0, 1, 0)) {
            val args = listOf(Value.I32(42), Value.I32(exit))
            val result = guest.invokeFunction(0, args)
            assertEquals(listOf(Value.I32(if (exit == 0) 130 else 86)), result)
            assertEquals(reference.invokeFunction(0, args), result)
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        }
        assertEquals(1, guest.store.code.registers.programs)
    }

    @Test
    fun anIsolatedLoopNeverCallsItselfInPlaceOfTheEnclosingFunction(): Unit = runBlocking {
        val i32 = BlockType.Single(ValType.I32)
        val program = I32Fixtures.module(parameters = 1, body = listOf(
            Instr.RefNull(HeapType.Extern), Instr.Drop(), LocalGet(0),
            Instr.If(i32, listOf(Loop(i32, listOf(
                LocalGet(0), I32Const(1), Numeric(0x6b), Instr.Call(0), Instr.Nop,
            ))), listOf(I32Const(42))),
        ))
        val guest = instance(program)
        assertEquals(listOf(Value.I32(42)), guest.invokeI32(3))
        assertEquals(0, guest.store.code.registers.programs)
    }
}
