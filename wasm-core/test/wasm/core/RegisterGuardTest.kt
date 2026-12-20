package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.CatchClause
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.Tag
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RegisterGuardTest {
    private val metered = StoreConfig(fuelEnabled = true, initialFuel = 1000)
    private val scalar = metered.copy(instructionCosts = InstructionCostTable { 1L })

    @Test
    fun coldArmReferencesRemainInTheGuestFrameAndDirectCallsKeepTheirArgumentsOnAMiss(): Unit = runBlocking {
        val external = RefType(HeapType.Extern, nullable = true)
        val program = validatedModule {
            types += FuncType(listOf(external, ValType.I32, ValType.I64), listOf(ValType.I64))
            functions += Function(0, listOf(external), listOf(
                LocalGet(2), I64Const(11), Numeric(0x7c), Instr.LocalSet(2),
                LocalGet(1), If(BlockType.Empty, listOf(LocalGet(0), Instr.LocalSet(3), Instr.Unreachable), emptyList()),
                LocalGet(2),
            ))
        }
        val guest = instance(program)
        val store = guest.store
        val stack = store.stack
        val marker = Value.Ref.Host(Any())
        val input = 0x7fff_0000_0000_0001L
        assertEquals(listOf(Value.I64(input + 11)), guest.invokeFunction(0, listOf(marker, Value.I32(0), Value.I64(input))))
        assertEquals(1, store.codeCacheStats().registerPrograms)
        for (fail in 0..1) {
            stack.values.addLast(marker)
            stack.values.addLastI32(fail)
            stack.values.addLastI64(input)
            assertFalse(guest.prepareCall(0, tail = false))
            if (fail == 0) {
                assertTrue(stack.frames.isEmpty())
                assertEquals(input + 11, stack.values.removeLastI64())
            }
        }
        assertEquals(1, stack.frames.size)
        val frame = stack.frames.last()
        val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertSame(marker, stack.locals[0])
        assertEquals(input, stack.locals.numericBits(2))
        assertFalse(plan.execute(store, frame))
        assertEquals(0, frame.controls.last().pc)
        assertSame(marker, stack.locals[0])
        assertEquals(input + 11, stack.locals.numericBits(2))
        assertEquals(Value.NULL_EXTERN, stack.locals[3])
        store.cancel()
    }

    @Test
    fun anEarlyReturnCanExitBeforeAnUnpaidCallWithATypedPrefix(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(ValType.I64, ValType.I32), listOf(ValType.I64))
            types += FuncType(listOf(ValType.I64), listOf(ValType.I64))
            functions += Function(0, emptyList(), listOf(
                LocalGet(1), If(BlockType.Empty, listOf(LocalGet(0), Instr.Return), emptyList()),
                LocalGet(0), LocalGet(0), I64Const(1), Numeric(0x7c), Instr.Call(1), Numeric(0x7c),
            ))
            functions += Function(1, emptyList(), listOf(I64Const(18), LocalGet(0), Numeric(0x7f)))
            functions += Function(0, emptyList(), listOf(LocalGet(0), LocalGet(1), Instr.Call(0)))
        }
        fun args(input: Long, early: Boolean) = listOf(Value.I64(input), Value.I32(if (early) 1 else 0))
        val direct = instance(program)
        direct.prepareCall(0, tail = false, arguments = args(10, false))
        val store = direct.store
        val frame = store.stack.frames.last()
        val control = frame.controls.last()
        val plan = checkNotNull(store.code.registers.plan(frame, control))
        assertTrue(plan.directCall)
        assertEquals(8, plan.frameCost)
        val before = store.meter.remaining
        assertFalse(plan.execute(store, frame))
        assertEquals(6, control.pc)
        assertEquals(before - 6, store.meter.remaining)
        assertEquals(listOf(Value.I64(10), Value.I64(11)), store.stack.values.toList())
        store.cancel()

        val guest = instance(program, metered)
        val reference = instance(program, scalar)
        for (input in listOf(3L, -1L, Long.MAX_VALUE)) for (early in listOf(true, false)) {
            val arguments = args(input, early)
            if (input == -1L && !early) {
                val expected = assertFailsWith<ExecutionTrap> { reference.invokeFunction(2, arguments) }
                val actual = assertFailsWith<ExecutionTrap> { guest.invokeFunction(2, arguments) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
            } else {
                assertEquals(reference.invokeFunction(2, arguments), guest.invokeFunction(2, arguments))
            }
            assertEquals(reference.store.fuel, guest.store.fuel)
        }
        assertEquals(1, guest.store.codeCacheStats().registerPrograms)
        guest.store.cancel()
        reference.store.cancel()
    }

    @Test
    fun rangeCheckRunsInRegistersUntilAnExceptionArmIsSelected(): Unit = runBlocking {
        val program = module(parameters = 2, pages = 1u, body = listOf(
            LocalGet(0), I32Const(0), Numeric(0x48),
            If(BlockType.Single(ValType.I32), listOf(I32Const(1)), listOf(LocalGet(0), LocalGet(1), Numeric(0x4e))),
            If(BlockType.Empty, listOf(
                Instr.RefNull(HeapType.Extern), Instr.Drop(),
                I32Const(0), LocalGet(0), Instr.Store(0x36, 0, 0u), Instr.Unreachable,
            ), emptyList()),
            LocalGet(0),
        ))
        val guest = instance(program, metered)
        val reference = instance(program, scalar)
        for (index in listOf(0, -1, 42, 43, 41)) {
            if (index in 0 until 42) {
                assertEquals(reference.invokeI32(index, 42), guest.invokeI32(index, 42))
            } else {
                val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(index, 42) }
                val actual = assertFailsWith<ExecutionTrap> { guest.invokeI32(index, 42) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                assertEquals(index, guest.memories.single().loadI32(0))
            }
            assertEquals(reference.store.fuel, guest.store.fuel)
            assertEquals(1, guest.store.code.registers.programs)
        }
    }

    @Test
    fun aTypedArmRestoresParametersBeforeTheThrowAndUnwindsToAnInterpretedCaller(): Unit = runBlocking {
        for (onTrue in listOf(true, false)) {
            val program = validatedModule {
                val i64 = listOf(ValType.I64)
                types += FuncType(i64, emptyList())
                types += FuncType(i64, i64)
                types += FuncType(i64 + ValType.I32, i64)
                tags += Tag(typeIndex = 0)
                functions += Function(2, emptyList(), listOf(Instr.TryTable(
                    BlockType.Single(ValType.I64),
                    listOf(CatchClause.Tagged(0, depth = 0, withReference = false)),
                    listOf(LocalGet(0), LocalGet(1), Instr.Call(1)),
                )))
                val failure = listOf(I64Const(7), Numeric(0x7c), Instr.Throw(0))
                functions += Function(2, emptyList(), listOf(
                    LocalGet(0), I64Const(11), Numeric(0x7c), LocalTee(0), LocalGet(1),
                    If(BlockType.TypeIndex(1), if (onTrue) failure else emptyList(), if (onTrue) emptyList() else failure),
                ))
            }
            val input = 0x1_0000_0000L
            fun args(fail: Boolean) = listOf(Value.I64(input), Value.I32(if (fail == onTrue) 1 else 0))
            val guest = instance(program, metered)
            val reference = instance(program, scalar)
            for (fail in listOf(false, true, false)) {
                val result = guest.invokeFunction(0, args(fail))
                assertEquals(listOf(Value.I64(input + if (fail) 18 else 11)), result)
                assertEquals(reference.invokeFunction(0, args(fail)), result)
                assertEquals(reference.store.fuel, guest.store.fuel)
                assertEquals(1, guest.store.code.registers.programs)
            }
            val direct = instance(program)
            direct.prepareCall(1, tail = false, arguments = args(true))
            val store = direct.store
            val frame = store.stack.frames.last()
            val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
            val before = store.meter.remaining
            assertFalse(plan.execute(store, frame))
            assertEquals(listOf(6, 0), List(frame.controls.size) { frame.controls[it].pc })
            assertEquals(before - 6, store.meter.remaining)
            assertEquals(listOf(Value.I64(input + 11)), store.stack.values.toList())
            store.cancel()
        }
    }
}
