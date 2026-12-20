package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class InlinePlanTest {
    private val any = RefType(HeapType.Any, nullable = true)
    private val ref = RefType(HeapType.Index(0), nullable = true)
    private val module = ModuleBuilder().apply {
        types += StructType(listOf(
            FieldType(StorageType.I8, Mutability.VAR),
            FieldType(StorageType.Value(any), Mutability.VAR),
            FieldType(StorageType.Value(ValType.F32), Mutability.VAR),
        ))
        types += StructType(emptyList())
        types += FuncType(listOf(any), listOf(ValType.I32))
        types += FuncType(listOf(ref), listOf(any))
        types += FuncType(listOf(ref), listOf(ValType.F32))
        types += FuncType(listOf(ref), listOf(ValType.I32))
        types += FuncType(listOf(ref), emptyList())
        functions += Function(2, listOf(ref), listOf(
            LocalGet(0), RefCast(ref), LocalTee(1), StructGet(0, 0, PackedExtension.Signed), Return,
        ))
        functions += Function(2, emptyList(), listOf(LocalGet(0), Call(0)))
        functions += Function(3, emptyList(), listOf(LocalGet(0), StructGet(0, 1)))
        functions += Function(4, emptyList(), listOf(LocalGet(0), StructGet(0, 2), Return))
        functions += Function(5, emptyList(), listOf(LocalGet(0), StructGet(0, 0, PackedExtension.Unsigned)))
        functions += Function(6, emptyList(), listOf(LocalGet(0), StructGet(0, 1), Return))
        functions += Function(6, emptyList(), listOf(LocalGet(0), Call(5)))
        functions += Function(5, emptyList(), listOf(
            LocalGet(0), Nop, StructGet(0, 0, PackedExtension.Signed), Return,
        ))
    }.build(ByteArray(0)).also(ModuleValidator::validate)

    private fun guest(config: StoreConfig) = Instance(Store(config), module, ResolvedImports())

    private fun Instance.receiver() = Value.Ref.Gc(newStruct(0, defaults = true).apply {
        this[0] = Value.I32(254)
        this[1] = Value.Ref.I31(-33)
        this[2] = Value.F32(Float.fromBits(0x7fc00123))
    })

    @Test
    fun globalReadsAndVoidGuardsCheckLiveStateAndTheTransientOperand(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            types += FuncType(emptyList(), emptyList())
            globals += Global(GlobalType(ValType.I32, Mutability.VAR), listOf(I32Const(0)))
            functions += Function(0, emptyList(), listOf(GlobalGet(0), Return))
            functions += Function(1, listOf(ValType.I32), listOf(
                GlobalGet(0), LocalTee(0), Numeric(0x45), If(BlockType.Empty, listOf(Return), emptyList()),
                LocalGet(0), I32Const(1), Numeric(0x6a), GlobalSet(0),
            ))
            functions += Function(0, emptyList(), listOf(Call(1), Call(0)))
            functions += Function(0, emptyList(), listOf(I32Const(42), Call(1)))
        }
        val guest = I32Fixtures.instance(program)
        val store = guest.store
        val before = store.meter.remaining
        assertFalse(guest.prepareCall(1, tail = false))
        assertFalse(guest.prepareCall(0, tail = false))
        assertEquals(0, store.stack.frames.size)
        assertEquals(before - 7, store.meter.remaining)
        assertEquals(0, store.stack.values.removeLastI32())
        guest.globals[0].set(Value.I32(41))
        assertEquals(listOf(Value.I32(42)), guest.invokeFunction(2, emptyList()))
        store.cancel()

        for (costs in listOf(null, InstructionCostTable { 1L })) {
            for (fuel in 0L..10L) {
                val config = StoreConfig(fuelEnabled = true, initialFuel = fuel, instructionCosts = costs)
                val metered = I32Fixtures.instance(program, config)
                if (fuel < 9L) assertFailsWith<OutOfFuel> { metered.invokeFunction(2, emptyList()) }
                else assertEquals(listOf(Value.I32(0)), metered.invokeFunction(2, emptyList()))
                assertEquals((fuel - 9).coerceAtLeast(0), metered.store.fuel)
                metered.store.cancel()
            }
            val limited = I32Fixtures.instance(program, StoreConfig(
                limits = ExecutionLimits(maxValueStackSlots = 1), fuelEnabled = true, initialFuel = 50, instructionCosts = costs,
            ))
            val trap = assertFailsWith<WasmTrap> { limited.invokeFunction(3, emptyList()) }
            assertEquals(listOf(1 to 0, 3 to 1), trap.guestStack.map { it.functionIndex to it.instructionIndex })
            assertEquals(47L, limited.store.fuel)
            limited.store.cancel()
        }
    }

    @Test
    fun fieldGuardsAndLengthsRecheckTheCurrentArrayAndEnterTheSlowArm(): Unit = runBlocking {
        val program = validatedModule {
            types += ArrayType(FieldType(StorageType.Value(ValType.I32), Mutability.VAR))
            types += StructType(listOf(
                FieldType(StorageType.Value(ref), Mutability.VAR), FieldType(StorageType.I8, Mutability.VAR),
            ))
            types += FuncType(listOf(RefType(HeapType.Index(1), nullable = true)), listOf(ValType.I32))
            functions += Function(2, emptyList(), listOf(LocalGet(0), StructGet(1, 0), ArrayLen, Return))
            fun guarded(otherwise: List<Instr>) = Function(2, emptyList(), listOf(
                LocalGet(0), StructGet(1, 0), RefIsNull, Numeric(0x45),
                If(BlockType.Empty, listOf(I32Const(-91), Return), otherwise),
                LocalGet(0), StructGet(1, 1, PackedExtension.Signed), Return,
            ))
            functions += guarded(emptyList())
            functions += guarded(listOf(Unreachable))
            for (i in 0..2) functions += Function(2, emptyList(), listOf(LocalGet(0), Call(i)))
        }
        val guest = I32Fixtures.instance(program, StoreConfig(fuelEnabled = true, initialFuel = 100))
        val root = guest.newStruct(1, defaults = true)
        val receiver = Value.Ref.Gc(root)
        val args = listOf(receiver)
        root[1] = Value.I32(254)
        val stack = guest.store.stack
        fun read(index: Int): Int {
            stack.values.addLast(receiver)
            assertFalse(guest.prepareCall(index, tail = false))
            assertEquals(0, stack.frames.size)
            return stack.values.removeLastI32()
        }
        assertEquals(-2, read(1))
        val miss = assertFailsWith<WasmTrap> { guest.invokeFunction(3, args) }
        assertEquals(TrapKind.NULL_REFERENCE, miss.kind)
        assertEquals(2, miss.guestStack.first().instructionIndex)
        assertFailsWith<WasmTrap> { guest.invokeFunction(5, args) }
        assertNull(guest.store.code.planFor(program.functions[2].body).inlinePlan)
        root[0] = Value.Ref.Gc(guest.newArray(0, 11))
        assertEquals(11, read(0))
        assertEquals(listOf(Value.I32(-91)), guest.invokeFunction(4, args))
        root[0] = Value.Ref.Gc(guest.newArray(0, 17))
        assertEquals(17, read(0))
        guest.store.cancel()
    }

    @Test
    fun argumentProjectionKeepsTheSelectedSlotAndChargesAnOptionalReturn() {
        val projections = validatedModule {
            types += FuncType(listOf(ValType.I32, any, ValType.F64), listOf(any))
            types += FuncType(listOf(ValType.F32), listOf(ValType.F32))
            functions += Function(0, emptyList(), listOf(LocalGet(1), Return))
            functions += Function(1, emptyList(), listOf(LocalGet(0)))
            functions += Function(1, listOf(ValType.F32), listOf(LocalGet(1)))
        }
        for (canonical in listOf(false, true)) {
            val guest = I32Fixtures.instance(projections, StoreConfig(canonicalizeNaNs = canonical))
            val store = guest.store
            val stack = store.stack
            val before = store.meter.remaining
            stack.values.addLastI64(19)
            stack.values.addLastI32(42)
            stack.values.addLast(Value.Ref.I31(-37))
            stack.values.addLastF64(2.0)
            assertFalse(guest.prepareCall(0, tail = false))
            assertEquals(listOf(Value.I64(19), Value.Ref.I31(-37)), stack.values.toList())
            assertEquals(before - 2, store.meter.remaining)
            stack.values.addLastF32(Float.fromBits(0x7fc00123))
            assertFalse(guest.prepareCall(1, tail = false))
            assertEquals(if (canonical) 0x7fc00000 else 0x7fc00123, stack.values.removeLastF32().toRawBits())
            assertEquals(before - 3, store.meter.remaining)
            assertEquals(0, stack.frames.size)
            // A declared local is initialized by the real frame.
            stack.values.addLastF32(77f)
            assertFalse(guest.prepareCall(2, tail = false))
            assertEquals(1, stack.frames.size)
            assertEquals(listOf(Value.F32(77f), Value.F32(0f)), stack.locals.toList())
            assertEquals(before - 3, store.meter.remaining)
            stack.clear()
            store.cancel()
        }
    }

    @Test
    fun successfulReadsReplaceOnlyTheReceiverAndChargeEverySourcePc() {
        for (canonical in listOf(false, true)) {
            val guest = guest(StoreConfig(canonicalizeNaNs = canonical))
            val receiver = guest.receiver()
            val store = guest.store
            val stack = store.stack
            stack.values.addLastI32(42)
            fun read(index: Int): Value {
                val before = store.meter.remaining
                stack.values.addLast(receiver)
                assertFalse(guest.prepareCall(index, tail = false))
                assertEquals(0, stack.frames.size)
                assertEquals(0, stack.locals.size)
                assertEquals(before - module.functions[index].body.size, store.meter.remaining)
                assertEquals(2, stack.values.size)
                return stack.values.removeLast()
            }
            assertEquals(Value.I32(-2), read(0))
            assertEquals(Value.Ref.I31(-33), read(2))
            val result = read(3) as Value.F32
            assertEquals(if (canonical) 0x7fc00000 else 0x7fc00123, result.v.toRawBits())
            assertEquals(Value.I32(254), read(4))
            assertEquals(42, stack.values.removeLastI32())
            assertNull(store.code.planFor(module.functions[7].body).inlinePlan)
            store.cancel()
        }
    }

    @Test
    fun theCalleeKeepsItsOwnFaultPcAndInputsOnAFailedGuard(): Unit = runBlocking {
        val guest = guest(StoreConfig(fuelEnabled = true, initialFuel = 50))
        suspend fun trap(value: Value, kind: TrapKind, pc: Int) {
            val before = guest.store.fuel
            val failure = assertFailsWith<WasmTrap> { guest.invokeFunction(1, listOf(value)) }
            assertEquals(kind, failure.kind)
            assertEquals(listOf(0 to pc, 1 to 1), failure.guestStack.map { it.functionIndex to it.instructionIndex })
            assertEquals(before - 2 - (pc + 1), guest.store.fuel)
        }
        trap(Value.NULL_GC, TrapKind.NULL_REFERENCE, 3)
        trap(Value.Ref.I31(13), TrapKind.CAST_FAILURE, 1)
        trap(Value.Ref.Gc(guest.newStruct(1, defaults = true)), TrapKind.CAST_FAILURE, 1)
        // A return in a void function discards values even if the body looks like a getter.
        assertEquals(emptyList(), guest.invokeFunction(6, listOf(guest.receiver())))
        guest.store.cancel()
    }

    @Test
    fun everyFuelPrefixMatchesSingleSteppingAndRespectsCallLimits(): Unit = runBlocking {
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            for (fuel in 0L..8L) {
                val guest = guest(StoreConfig(fuelEnabled = true, initialFuel = fuel, instructionCosts = costs))
                val args = listOf(guest.receiver())
                if (fuel < 7L) {
                    val trap = assertFailsWith<OutOfFuel> { guest.invokeFunction(1, args) }
                    val top = trap.guestStack.first()
                    assertEquals(if (fuel < 2) 1 else 0, top.functionIndex)
                    assertEquals(if (fuel < 2) fuel.toInt() else fuel.toInt() - 2, top.instructionIndex)
                } else {
                    assertEquals(listOf(Value.I32(-2)), guest.invokeFunction(1, args))
                }
                assertEquals((fuel - 7).coerceAtLeast(0), guest.store.fuel)
                guest.store.cancel()
            }
        }
        for (limits in listOf(ExecutionLimits(maxFrames = 1), ExecutionLimits(maxLocalStackSlots = 2))) {
            val guest = guest(StoreConfig(limits = limits))
            val trap = assertFailsWith<WasmTrap> { guest.invokeFunction(1, listOf(guest.receiver())) }
            assertEquals(TrapKind.CALL_STACK_EXHAUSTED, trap.kind)
            guest.store.cancel()
        }
    }

    @Test
    fun observersAndShortCountdownsKeepTheCalleeFrame(): Unit = runBlocking {
        val calls = mutableListOf<Int>()
        val listener = object : ExecutionListener {
            override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
                calls += functionIndex
            }
        }
        val guest = guest(StoreConfig(listener = listener))
        assertEquals(listOf(Value.I32(-2)), guest.invokeFunction(1, listOf(guest.receiver())))
        assertEquals(listOf(1, 0), calls)
        guest.store.cancel()

        val short = guest(StoreConfig(checkpointInterval = 5))
        val receiver = short.receiver()
        short.store.stack.values.addLast(receiver)
        assertFalse(short.prepareCall(0, tail = false))
        val stack = short.store.stack
        assertEquals(1, stack.frames.size)
        assertEquals(0, stack.frames.last().nextInstructionIndex)
        assertSame(receiver, stack.locals[0])
        assertEquals(0, stack.values.size)
        stack.clear()
        short.store.cancel()
    }
}
