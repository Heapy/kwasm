package io.heapy.kwasm

import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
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

class FieldReadTest {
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
            assertNull(store.code.planFor(module.functions[7].body).fieldRead)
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
