package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.GlobalGet
import io.heapy.kwasm.binary.Instr.GlobalSet
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.MAX_REGISTERS
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RegisterGlobalTest {
    @Test
    fun aSharedPlanChecksImportAliasesAtEntryAndPreservesAllScalarBits(): Unit = runBlocking {
        for ((type, value) in listOf(
            ValType.I32 to Value.I32(-13),
            ValType.I64 to Value.I64(0x1234_5678_89ab_cdefL),
            ValType.F32 to Value.F32(Float.fromBits(0x7fc01234)),
            ValType.F64 to Value.F64(Double.fromBits(0x7ff8_0123_4567_89abL)),
        )) {
            val global = GlobalType(type, Mutability.VAR)
            val program = validatedModule {
                types += FuncType(listOf(type), listOf(type, type))
                imports += Import("state", "a", ImportDesc.Global(global))
                imports += Import("state", "b", ImportDesc.Global(global))
                types += FuncType(emptyList(), listOf(type, type))
                functions += Function(0, emptyList(), listOf(Loop(BlockType.TypeIndex(1), listOf(
                    GlobalGet(1), LocalGet(0), GlobalSet(0), GlobalGet(1),
                ))))
            }
            val store = Store()
            val a = GlobalInstance(global)
            val b = GlobalInstance(global)
            val old = b.value
            val distinct = Instance(store, program, ResolvedImports(globals = listOf(a, b)))
            assertEquals(listOf(old, old), distinct.invokeFunction(0, listOf(value)))
            assertEquals(1, store.codeCacheStats().registerPrograms)
            val aliased = Instance(store, program, ResolvedImports(globals = listOf(b, b)))
            val results = aliased.invokeFunction(0, listOf(value))
            assertEquals(old, results.first())
            for (result in listOf(a.value, b.value, results.last())) when (value) {
                is Value.F32 -> assertEquals(value.v.toRawBits(), (result as Value.F32).v.toRawBits())
                is Value.F64 -> assertEquals(value.v.toRawBits(), (result as Value.F64).v.toRawBits())
                else -> assertEquals(value, result)
            }
            store.cancel()
        }
    }

    @Test
    fun directReadersReloadImportedAndLocalValuesFromTheCallee(): Unit = runBlocking {
        val global = GlobalType(ValType.I32, Mutability.VAR)
        val program = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            imports += Import("state", "base", ImportDesc.Global(global))
            globals += Global(global, listOf(I32Const(3)))
            functions += Function(0, emptyList(), listOf(
                GlobalGet(0), GlobalGet(1), Numeric(0x6a), I32Const(2), Numeric(0x6c),
            ))
            functions += Function(0, emptyList(), listOf(Call(0)))
        }
        val plan = checkNotNull(program.planRegisterBody(0, program.functions[0].body, ControlKind.Function, null, false))
        plan.verifyStackMaps(program, 0)
        assertTrue(plan.directCall)
        assertEquals(2, plan.globalCount)
        val store = Store()
        fun guest() = Instance(store, program, ResolvedImports(globals = listOf(GlobalInstance(global))))
        val first = guest()
        val second = guest()
        first.globals[0].set(Value.I32(10))
        second.globals[0].set(Value.I32(100))
        second.globals[1].set(Value.I32(11))
        assertEquals(listOf(Value.I32(26)), first.invokeFunction(1, emptyList()))
        assertEquals(listOf(Value.I32(222)), second.invokeFunction(1, emptyList()))
        first.globals[1].set(Value.I32(5))
        assertEquals(listOf(Value.I32(30)), first.invokeFunction(1, emptyList()))
        assertEquals(1, store.codeCacheStats().registerPrograms)
        store.cancel()
    }

    @Test
    fun globalSlotsCannotOverlapAFullOperandStack(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            globals += Global(GlobalType(ValType.I32, Mutability.CONST), listOf(I32Const(43)))
            functions += Function(0, List(MAX_REGISTERS - 1) { ValType.I32 }, listOf(
                Loop(BlockType.Single(ValType.I32), listOf(GlobalGet(0))),
            ))
        }
        assertNull(program.planRegisterBody(0, program.functions[0].body, ControlKind.Function, null, false))
        val guest = I32Fixtures.instance(program)
        assertEquals(listOf(Value.I32(43)), guest.invokeFunction(0, emptyList()))
        assertEquals(0, guest.store.codeCacheStats().registerPrograms)
        guest.store.cancel()
    }

    @Test
    fun aWideConstantAndAGlobalCanUseTheLastTwoSlots(): Unit = runBlocking {
        val delta = 0x1_0000_0001L
        val program = validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I64))
            globals += Global(GlobalType(ValType.I64, Mutability.VAR), listOf(I64Const(-9)))
            functions += Function(0, List(MAX_REGISTERS - 5) { ValType.I32 }, listOf(
                Loop(BlockType.Empty, listOf(
                    GlobalGet(0), I64Const(delta), Numeric(0x7c), GlobalSet(0),
                    LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
                )),
                GlobalGet(0),
            ))
        }
        val plan = checkNotNull(program.planRegisterBody(0, program.functions[0].body, ControlKind.Function, null, false))
        plan.verifyStackMaps(program, 0)
        assertEquals(1, plan.globalCount)
        assertEquals(MAX_REGISTERS - 1, plan.globalBase)
        assertEquals(plan.locals + plan.peak + 1, plan.globalBase)
        val guest = I32Fixtures.instance(program)
        val expected = Value.I64(9 * delta - 9)
        assertEquals(listOf(expected), guest.invokeFunction(0, listOf(Value.I32(9))))
        assertEquals(expected, guest.globals[0].value)
        guest.store.cancel()
    }

    @Test
    fun aFaultAfterAnUpdateCannotReplayTheWriteOnAWarmedCall(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            globals += Global(GlobalType(ValType.I32, Mutability.VAR), listOf(I32Const(0)))
            functions += Function(0, emptyList(), listOf(
                GlobalGet(0), I32Const(1), Numeric(0x6a), GlobalSet(0),
                GlobalGet(0), I32Const(2), Numeric(0x6c), LocalGet(0), Numeric(0x6d),
            ))
            functions += Function(0, emptyList(), listOf(LocalGet(0), Call(0)))
        }
        val plan = checkNotNull(program.planRegisterBody(0, program.functions[0].body, ControlKind.Function, null, false))
        plan.verifyStackMaps(program, 0)
        assertFalse(plan.directCall)
        assertEquals(1, plan.globalCount)
        assertTrue(plan.global(0).written)
        plan.code[plan.code.lastIndex] = 0 // Corrupt the write-back flag.
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(program, 0) }
        val guest = I32Fixtures.instance(program)
        assertEquals(listOf(Value.I32(2)), guest.invokeFunction(1, listOf(Value.I32(1))))
        val trap = assertFailsWith<ExecutionTrap> { guest.invokeFunction(1, listOf(Value.I32(0))) }
        assertEquals(listOf(0 to 8, 1 to 1), trap.guestStack.map { it.functionIndex to it.instructionIndex })
        assertEquals(Value.I32(2), guest.globals.single().value)
        guest.store.cancel()
    }

    @Test
    fun eachFuelBoundaryCommitsOnlyTheCompletedGlobalWrites(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            globals += Global(GlobalType(ValType.I32, Mutability.VAR), listOf(I32Const(0)))
            functions += Function(0, emptyList(), listOf(
                Loop(BlockType.Empty, listOf(
                    GlobalGet(0), I32Const(3), Numeric(0x6a), GlobalSet(0),
                    LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
                )),
                GlobalGet(0),
            ))
        }
        for (balance in 0L..65L) {
            val config = StoreConfig(fuelEnabled = true, initialFuel = balance, checkpointInterval = 17)
            val guest = I32Fixtures.instance(program, config)
            val reference = I32Fixtures.instance(program, config.copy(instructionCosts = InstructionCostTable { 1L }))
            for (vm in listOf(reference, guest)) vm.globals[0].set(Value.I32(11))
            suspend fun Instance.run() = try {
                invokeFunction(0, listOf(Value.I32(7)))
            } catch (fault: OutOfFuel) {
                fault.guestStack
            }
            assertEquals(reference.run(), guest.run(), "fuel=$balance")
            assertEquals(reference.globals[0].value, guest.globals[0].value, "fuel=$balance")
            assertEquals(reference.store.fuel, guest.store.fuel)
            if (balance == 65L) {
                assertTrue(guest.store.codeCacheStats().registerPrograms > 0)
                assertEquals(Value.I32(32), guest.globals[0].value)
            }
            reference.store.cancel()
            guest.store.cancel()
        }
    }
}
