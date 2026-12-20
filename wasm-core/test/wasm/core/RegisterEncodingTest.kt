package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.MAX_REGISTERS
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.RegisterSite
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RegisterEncodingTest {
    @Test
    fun sourceWordsKeepFullPlanBoundsAndRejectOverflow() {
        val site = RegisterSite(1024, MAX_REGISTERS, 1023, 0x7ffffe, 1024)
        assertEquals(1024, site.pc)
        assertEquals(MAX_REGISTERS, site.height)
        assertEquals(1023, site.offset)
        assertEquals(1024, site.after)
        assertEquals(0x7ffffe, site.recovery)
        assertEquals(-1, RegisterSite(0, 0, 0, -1, 0).recovery)
        assertFailsWith<IllegalStateException> { RegisterSite(0x800, 0, 0, -1, 0) }
        assertFailsWith<IllegalStateException> { RegisterSite(0, 256, 0, -1, 0) }
        assertFailsWith<IllegalStateException> { RegisterSite(0, 0, 0, 0x7fffff, 0) }
        assertFailsWith<IllegalStateException> { RegisterSite(0, 0, 1, -1, 0) }
        assertFailsWith<IllegalStateException> { RegisterSite(0, 0, 0, -1, 0x800) }
    }

    @Test
    fun aLoopSharesWideConstantsUntilTheFrameIsFullAndChargesEveryUse(): Unit = runBlocking {
        val increment = 0x1_0000_0001L
        for (full in listOf(false, true)) {
            val program = validatedModule {
                types += FuncType(listOf(ValType.I32), listOf(ValType.I64))
                types += FuncType(listOf(ValType.I64), listOf(ValType.I64))
                val locals = if (full) MAX_REGISTERS - 4 else 0
                functions += Function(0, List(locals) { ValType.I32 }, listOf(
                    I64Const(7),
                    Instr.Loop(BlockType.TypeIndex(1), listOf(
                        I64Const(increment), Instr.Numeric(0x7c),
                        I64Const(increment), Instr.Numeric(0x7c),
                        LocalGet(0), I32Const(1), Instr.Numeric(0x6b), Instr.LocalTee(0), Instr.BrIf(0),
                    )),
                ))
            }
            val plan = checkNotNull(program.planRegisterBody(
                0, program.functions.single().body, ControlKind.Function, null, false,
            ))
            plan.verifyStackMaps(program, 0)
            val constants = plan.sites.indices.filter { plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.CONST }
            if (full) {
                assertEquals(MAX_REGISTERS, plan.locals + plan.peak)
                assertEquals(3, constants.size)
                assertTrue(constants.all { plan.sites[it].after > 0 })
            } else {
                assertEquals(2, constants.size)
                assertEquals(0, plan.sites[0].after)
                assertEquals(plan.locals + plan.peak, plan.code[0] shr RegisterOp.PAYLOAD_SHIFT)
                assertEquals(plan.locals + plan.peak + 1, plan.stride)
                assertEquals(1, plan.code[1])
                assertEquals(1, plan.code[2])
            }
            val guest = instance(program, StoreConfig(fuelEnabled = true, initialFuel = 1000))
            assertEquals(listOf(Value.I64(7 + 26 * increment)), guest.invokeFunction(0, listOf(Value.I32(13))))
            assertEquals(1000L - 2 - 13 * 9, guest.store.fuel)
            guest.store.cancel()
        }
    }

    @Test
    fun aFaultCanRecoverItsAddressFromAnEntryConstant() {
        val program = module(parameters = 1, pages = 1u, body = listOf(
            Instr.Loop(BlockType.Empty, listOf(
                I32Const(-1), Instr.Load(0x28, 0, 0u), Instr.Drop(),
                LocalGet(0), I32Const(1), Instr.Numeric(0x6b), Instr.LocalTee(0), Instr.BrIf(0),
            )),
            LocalGet(0),
        ))
        val guest = instance(program)
        val store = guest.store
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(2)))
        val frame = store.stack.frames.last()
        val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        plan.verifyStackMaps(program, 0)
        val row = plan.sites.indices.single { plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.LOAD }
        assertEquals(plan.locals + plan.peak, plan.operand(plan.sites[row], 0))
        val before = store.meter.remaining
        assertFalse(plan.execute(store, frame))
        assertEquals(1, frame.controls.last().pc)
        assertEquals(before - 2, store.meter.remaining)
        assertEquals(listOf(Value.I32(-1)), store.stack.values.toList())
        plan.code[0] = ScalarOp.MOVE
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(program, 0) }
        store.cancel()
    }

    @Test
    fun sourceAndNestingLimitsApplyBeforeDroppingNoOps(): Unit = runBlocking {
        for (size in listOf(1024, 1025)) for (depth in listOf(31, 32)) {
            var body: List<Instr> = List(size - depth - 1) { Instr.Nop } + I32Const(42)
            repeat(depth) { body = listOf(Instr.Block(BlockType.Single(ValType.I32), body)) }
            val program = module(body = body)
            val guest = instance(program, StoreConfig(fuelEnabled = true, initialFuel = 2048))
            assertEquals(listOf(Value.I32(42)), guest.invokeFunction(0, emptyList()))
            assertEquals(2048L - size, guest.store.fuel)
            // The root function occupies the first of the 32 scopes.
            val admitted = size == 1024 && depth == 31
            assertEquals(if (admitted) 1 else 0, guest.store.code.registers.programs)
            guest.store.cancel()
        }
    }

    @Test
    fun maximumOverlappingTransferPreservesBothBanksAndRejectsAnOversizedFrame(): Unit = runBlocking {
        fun bits(index: Int) = (index.toLong() shl 32) or (index + 1L)
        for (count in listOf(MAX_REGISTERS - 1, MAX_REGISTERS)) {
            val program = validatedModule {
                types += FuncType(emptyList(), List(count) { ValType.I64 })
                functions += Function(0, emptyList(), buildList {
                    add(I32Const(-1))
                    repeat(count) { add(I64Const(bits(it))) }
                    add(Instr.Br(0))
                })
            }
            val guest = instance(program, StoreConfig(fuelEnabled = true, initialFuel = 500))
            assertEquals(List(count) { Value.I64(bits(it)) }, guest.invokeFunction(0, emptyList()))
            assertEquals(500L - count - 2, guest.store.fuel)
            assertEquals(if (count < MAX_REGISTERS) 1 else 0, guest.store.code.registers.programs)
            guest.store.cancel()
        }
    }

    @Test
    fun theLastRegisterFitsInTheTopByteOfARecoveryWord() {
        val program = module(parameters = 1, locals = MAX_REGISTERS - 5, pages = 1u, body = buildList {
            repeat(3) { add(LocalGet(0)) }
            add(I32Const(-1))
            add(Instr.Load(0x28, 0, 0u))
            repeat(3) { add(Instr.Numeric(0x6a)) }
            repeat(8) { add(Instr.Nop) }
        })
        val guest = instance(program)
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(42)))
        val frame = guest.store.stack.frames.last()
        val plan = checkNotNull(guest.store.code.registers.plan(frame, frame.controls.last()))
        plan.verifyStackMaps(program, 0)
        val load = if (USE_REGISTER_SUPERINSTRUCTIONS) RegisterOp.LOAD_I32 else ScalarOp.LOAD
        val row = plan.sites.indices.single { plan.code[it * RegisterOp.WIDTH] and 255 == load }
        assertEquals(0x7f000000, plan.code[plan.sites[row].recovery])
        assertFalse(plan.execute(guest.store, frame))
        assertEquals(4, frame.controls.last().pc)
        assertEquals(List(3) { Value.I32(42) } + Value.I32(-1), guest.store.stack.values.toList())
        guest.store.cancel()
    }

    @Test
    fun tableBudgetIncludesTheDefaultAndItsOwnTransfer(): Unit = runBlocking {
        for (arms in listOf(1023, 1024)) {
            val program = module(parameters = 1, body = buildList {
                repeat(13) { add(Instr.Nop) }
                add(I32Const(8))
                add(I32Const(17))
                add(LocalGet(0))
                add(Instr.BrTable(IntArray(arms), 0))
            })
            val body = program.functions.single().body
            val plan = program.planRegisterBody(0, body, ControlKind.Function, null, false)
            assertEquals(arms == 1023, plan != null)
            plan?.verifyStackMaps(program, 0)
            val guest = instance(program)
            for (index in listOf(0, arms - 1, arms, -1)) {
                assertEquals(listOf(Value.I32(17)), guest.invokeFunction(0, listOf(Value.I32(index))))
            }
            guest.store.cancel()
        }
    }
}
