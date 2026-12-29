package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.InlinePlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class InlineGetterTest {
    private val any = RefType(HeapType.Any, nullable = true)
    private val ref = RefType(HeapType.Index(0), nullable = true)

    private fun program(
        returns: Int = 7,
        extra: List<Instr> = emptyList(),
        imported: Boolean = false,
    ): Module = validatedModule {
        types += StructType(listOf(
            FieldType(StorageType.Value(any), Mutability.VAR),
            FieldType(StorageType.I8, Mutability.VAR),
        ))
        types += FuncType(listOf(ref), listOf(any))
        types += FuncType(listOf(ref), listOf(ValType.I32))
        fun end(mask: Int) = if (returns and mask == 0) emptyList() else listOf(Return)
        if (imported) imports += Import("test", "first", ImportDesc.Function(1))
        else functions += Function(1, emptyList(), listOf(LocalGet(0), StructGet(0, 0)) + end(1))
        val value = listOf(LocalGet(0)) + extra + StructGet(0, 1, PackedExtension.Signed) + end(2)
        functions += Function(2, emptyList(), value)
        functions += Function(2, listOf(ValType.I32), listOf(
            LocalGet(0), Call(0), RefIsNull, Numeric(0x45),
            If(BlockType.Empty, listOf(I32Const(91), Return), emptyList()),
            LocalGet(0), Call(1),
        ) + end(4))
        functions += Function(2, emptyList(), listOf(LocalGet(0), Call(2)))
    }

    private fun Instance.receiver() = Value.Ref.Gc(newStruct(0, defaults = true).apply { this[1] = Value.I32(254) })

    @Test
    fun bothGetterLengthsAndTheFinalReturnContributeExactCharges() {
        for (returns in 0..7) {
            val module = program(returns)
            val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 80, checkpointInterval = 31))
            val guest = Instance(store, module, ResolvedImports())
            val plan = assertIs<InlinePlan.FieldIfNull>(store.code.planFor(module.functions[2].body, module).inlinePlan)
            val cost = 11 + returns.countOneBits()
            val through = 9 + (returns and 1)
            assertEquals(cost, plan.cost)
            assertEquals(through, plan.throughLastCall)
            store.stack.values.addLastI32(42)
            store.stack.values.addLast(guest.receiver())
            assertFalse(guest.prepareCall(2, tail = false))
            assertEquals(0, store.stack.frames.size)
            assertEquals(31 - (cost - through), store.meter.remaining)
            assertEquals(80L - cost, store.fuel)
            assertEquals(-2, store.stack.values.removeLastI32())
            assertEquals(42, store.stack.values.removeLastI32())
            store.cancel()
        }
    }

    @Test
    fun cachedGuardsRecheckBothFieldsAndReplayAFaultInTheOriginalGetter(): Unit = runBlocking {
        val module = program()
        val guest = I32Fixtures.instance(module, StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 1)))
        guest.store.enableProfiling()
        val root = guest.newStruct(0, defaults = true)
        val args = listOf(Value.Ref.Gc(root))
        root[1] = Value.I32(128)
        assertEquals(listOf(Value.I32(-128)), guest.invokeFunction(3, args))
        assertEquals(2, guest.store.codeCacheStats().plannedBodies)
        for (i in 0..3) assertEquals(FunctionProfile(1, 0), guest.store.functionProfile(module, i))
        root[0] = Value.Ref.I31(1)
        assertEquals(listOf(Value.I32(91)), guest.invokeFunction(3, args))
        root[1] = Value.I32(12)
        root[0] = Value.NULL_GC
        assertEquals(listOf(Value.I32(12)), guest.invokeFunction(3, args))
        val trap = assertFailsWith<WasmTrap> { guest.invokeFunction(3, listOf(Value.NULL_GC)) }
        assertEquals(TrapKind.NULL_REFERENCE, trap.kind)
        assertEquals(listOf(0 to 1, 2 to 1, 3 to 1), trap.guestStack.map { it.functionIndex to it.instructionIndex })
        assertEquals(14L, guest.store.executionProfile()?.functions)
        for (i in 0..3) {
            val entries = if (i == 1) 2L else 4L
            assertEquals(FunctionProfile(entries, 0), guest.store.functionProfile(module, i))
        }
        guest.store.cancel()
    }

    private data class Result(
        val fuel: Long,
        val values: List<Value>? = null,
        val kind: TrapKind? = null,
        val trace: List<GuestStackFrame>? = null,
    )

    @Test
    fun allFuelPrefixesAndNestedFrameLimitsMatchSingleStepping(): Unit = runBlocking {
        val module = program()
        suspend fun run(config: StoreConfig): Result {
            val guest = I32Fixtures.instance(module, config)
            return try {
                val values = guest.invokeFunction(3, listOf(guest.receiver()))
                Result(guest.store.fuel, values)
            } catch (trap: WasmTrap) {
                Result(guest.store.fuel, kind = trap.kind, trace = trap.guestStack)
            } finally {
                guest.store.cancel()
            }
        }
        val config = StoreConfig(fuelEnabled = true, initialFuel = 80)
        for (interval in listOf(1, 14, 15, 31)) for (fuel in 0L..18L) {
            val mode = config.copy(initialFuel = fuel, checkpointInterval = interval)
            val result = run(mode)
            assertEquals(run(mode.copy(instructionCosts = InstructionCostTable { 1L })), result, "$interval / $fuel")
            if (fuel >= 16) assertEquals(Result(fuel - 16, listOf(Value.I32(-2))), result)
        }
        for (limits in listOf(ExecutionLimits(maxFrames = 2), ExecutionLimits(maxLocalStackSlots = 3))) {
            val mode = config.copy(limits = limits)
            val result = run(mode)
            assertEquals(run(mode.copy(listener = I32Fixtures.observed.listener)), result)
            assertEquals(TrapKind.CALL_STACK_EXHAUSTED, result.kind)
        }
    }

    @Test
    fun importsCannotBeReplacedByALocalRead() {
        val module = program(imported = true)
        val guard = module.functions[1].body
        assertNull(ExecutionCode().planFor(guard, module).inlinePlan)
    }

    @Test
    fun pendingPollOrNontrivialGetterKeepsTheOriginalFrame() {
        for (plain in listOf(true, false)) {
            val module = program(extra = if (plain) emptyList() else listOf(Nop))
            val guest = I32Fixtures.instance(module)
            val store = guest.store
            val receiver = guest.receiver()
            store.stack.values.addLast(receiver)
            if (plain) store.controller.signals.requestPause()
            val before = store.meter.remaining
            assertFalse(guest.prepareCall(2, tail = false))
            val frame = store.stack.frames.last()
            assertEquals(2, frame.functionIndex)
            assertEquals(0, frame.nextInstructionIndex)
            assertSame(receiver, store.stack.locals[0])
            assertEquals(before, store.meter.remaining)
            if (plain) store.controller.signals.releasePauses(1)
            else assertNull(frame.controls.last().bodyPlan.inlinePlan)
            store.stack.clear()
            store.cancel()
        }
    }
}
