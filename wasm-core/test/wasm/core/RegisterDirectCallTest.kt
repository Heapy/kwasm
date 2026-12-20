package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking

class RegisterDirectCallTest {
    private val checked = module(parameters = 1, body = listOf(
        LocalGet(0), I32Const(0), Numeric(0x48),
        If(BlockType.Empty, listOf(Instr.Unreachable), emptyList()),
        LocalGet(0),
    ))

    @Test
    fun cachedCallsCommitOnlyTheSuccessfulPathAndRespectTheOriginalPeak(): Unit = runBlocking {
        val guest = instance(checked, StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 2)))
        guest.invokeI32(1)
        val stack = guest.store.stack
        val meter = guest.store.meter
        val before = meter.remaining
        stack.values.addLastI32(7)
        assertFalse(guest.prepareCall(0, tail = false))
        assertEquals(0, stack.frames.size)
        assertEquals(0, stack.locals.size)
        assertEquals(7, stack.values.removeLastI32())
        assertEquals(before - 5, meter.remaining)

        fun retry(value: Int) {
            val remaining = meter.remaining
            stack.values.addLastI32(value)
            assertFalse(guest.prepareCall(0, tail = false))
            assertEquals(remaining, meter.remaining)
            assertEquals(1, stack.frames.size)
            assertEquals(0, stack.frames.last().nextInstructionIndex)
            assertEquals(value, stack.locals.getI32(0))
            stack.clear()
        }
        retry(-1)
        stack.values.addLastI32(8)
        retry(7)
        meter.remaining = 5
        retry(7)
        guest.store.cancel()
    }

    @Test
    fun mixedCallsZeroLocalsKeepThePrefixAndReplayFaultsWithBothFrames(): Unit = runBlocking {
        val module = validatedModule {
            val pair = listOf(ValType.I64, ValType.I32)
            types += FuncType(pair, pair)
            functions += Function(0, listOf(ValType.I64), listOf(
                LocalGet(0), LocalGet(2), Numeric(0x7c), LocalTee(2),
                LocalGet(1), If(BlockType.Empty, listOf(Instr.Unreachable), emptyList()), I32Const(8),
            ))
            functions += Function(0, emptyList(), listOf(LocalGet(0), LocalGet(1), Call(0)))
        }
        val config = StoreConfig(fuelEnabled = true, initialFuel = 500)
        val guest = instance(module, config)
        val scalar = instance(module, config.copy(instructionCosts = InstructionCostTable { 1L }))
        val wide = Value.I64(0x1234_5678_90ab_cdefL)
        for (flag in listOf(0, 0, 1, 0)) {
            val args = listOf(wide, Value.I32(flag))
            if (flag == 0) {
                assertEquals(scalar.invokeFunction(1, args), guest.invokeFunction(1, args))
            } else {
                val expected = assertFailsWith<WasmTrap> { scalar.invokeFunction(1, args) }
                val actual = assertFailsWith<WasmTrap> { guest.invokeFunction(1, args) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                assertEquals(2, actual.guestStack.size)
            }
            assertEquals(scalar.store.fuel, guest.store.fuel)
        }
        val stack = guest.store.stack
        stack.values.addLast(Value.NULL_GC)
        stack.values.addLast(wide)
        stack.values.addLastI32(0)
        assertFalse(guest.prepareCall(0, tail = false))
        assertEquals(0, stack.frames.size)
        assertEquals(listOf(Value.NULL_GC, wide, Value.I32(8)), stack.values.toList())
        guest.store.cancel()
        scalar.store.cancel()
    }

    @Test
    fun warmedDivisionKeepsTheUnpaidPcAndCalleeTrapAtEveryFuelBoundary(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(
                LocalGet(0), I32Const(0), Numeric(0x48),
                If(BlockType.Empty, listOf(Instr.Unreachable), emptyList()),
                I32Const(87), LocalGet(0), Numeric(0x6d),
            ))
            functions += Function(0, emptyList(), listOf(
                I32Const(1), Call(0), LocalGet(0), Call(0), Numeric(0x6a),
            ))
        }
        for (balance in 0L..21L) for (value in listOf(0, 3)) {
            val config = StoreConfig(fuelEnabled = true, initialFuel = balance)
            val guest = instance(program, config)
            val reference = instance(program, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val args = listOf(Value.I32(value))
            val expected = try {
                reference.invokeFunction(1, args)
            } catch (trap: WasmTrap) {
                val actual = assertFailsWith<WasmTrap> { guest.invokeFunction(1, args) }
                assertEquals(trap.kind, actual.kind)
                assertEquals(trap.guestStack, actual.guestStack)
                null
            }
            if (expected != null) assertEquals(expected, guest.invokeFunction(1, args))
            assertEquals(reference.store.fuel, guest.store.fuel)
            guest.store.cancel()
            reference.store.cancel()
        }
    }
}
