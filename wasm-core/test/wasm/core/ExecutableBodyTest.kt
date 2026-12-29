package io.heapy.kwasm

import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.lower
import io.heapy.kwasm.ir.operation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ExecutableBodyTest {
    @Test
    fun nineBitVectorSubcodesDoNotAliasEffectFlags() {
        val codes = listOf(0x00, 0x100, 0x13, 0x113)
        val source = FrozenInstructions.Builder().freeze(codes.map { code ->
            val op = checkNotNull(SimdOperator.fromCode(code))
            op.plain ?: Instr.Simd.Memory(op, 0, 4, 0uL)
        })
        val cached = ExecutableBody(source)
        for (pc in source.indices) {
            val op = cached[pc]
            assertEquals(null.operation(source, pc), op)
            assertEquals(0xfd, op.primaryOpcode)
            assertEquals(codes[pc], op.subOpcode)
            assertEquals(pc == 0, op.mayTrap)
            assertFalse(op.needsRuntime || op.changesControl || op.callCheckpoint)
            assertEquals(0, op.pureI32Arity)
        }
    }

    @Test
    fun cachedAndOnDemandLoweringAgreeAtEachSourcePc() {
        val nan = Float.fromBits(0xFFC12345u.toInt())
        val source = FrozenInstructions.Builder().freeze(listOf(
            Instr.I32Const(Int.MIN_VALUE), Instr.F32Const(nan), Instr.BrIf(4), Instr.Call(91),
            Instr.Load(0x28, 2, UInt.MAX_VALUE, 4095), Instr.Store(0x38, 2, 0x80000000u, 32),
            Instr.Numeric(0x6C), Instr.Numeric(0x6D), Instr.RefAsNonNull,
            Instr.StructNew(0), Instr.TableGrow(0), Instr.Numeric(0x07FC),
        ))
        val ir = ExecutableBody(source)
        assertEquals(source.size, ir.size)
        for (pc in source.indices) {
            assertEquals(ir[pc], null.operation(source, pc))
            if (!ir[pc].needsRuntime) assertEquals(source[pc].opcode, ir[pc].opcode)
        }
        assertEquals(Int.MIN_VALUE, ir[0].immediate)
        assertEquals(nan.toRawBits(), ir[1].immediate)
        assertTrue(ir[2].changesControl)
        assertEquals(4, ir[2].immediate)
        assertEquals(91, ir[3].immediate)
        assertEquals(4095, ir[4].memoryIndex)
        assertEquals(UInt.MAX_VALUE.toULong(), ir[4].offset)
        assertEquals(32, ir[5].memoryIndex)
        assertEquals(0x80000000uL, ir[5].offset)
        assertFalse(ir[6].mayTrap)
        assertTrue(ir[7].mayTrap)
        assertTrue(ir[8].mayTrap)
        assertFalse(ir[9].needsRuntime)
        assertTrue(ir[9].mayTrap)
        assertFalse(ir[10].needsRuntime)
        assertTrue(ir[10].mayTrap)
        assertFalse(ir[11].needsRuntime)
    }

    @Test
    fun allGcOpcodesKeepThePrefixAndOnlyExecutionImmediates() {
        val source = RefType(HeapType.Any, nullable = true)
        val target = RefType(HeapType.I31, nullable = false)
        val ops = listOf(
            Instr.StructNew(5), Instr.StructNew(5, defaults = true),
            Instr.StructGet(5, 3), Instr.StructGet(5, 3, Instr.PackedExtension.Signed),
            Instr.StructGet(5, 3, Instr.PackedExtension.Unsigned), Instr.StructSet(5, 3),
            Instr.ArrayNew(5), Instr.ArrayNew(5, defaults = true), Instr.ArrayNewFixed(5, 2u),
            Instr.ArrayNewData(5, 8), Instr.ArrayNewElem(5, 8),
            Instr.ArrayGet(5), Instr.ArrayGet(5, Instr.PackedExtension.Signed),
            Instr.ArrayGet(5, Instr.PackedExtension.Unsigned), Instr.ArraySet(5), Instr.ArrayLen,
            Instr.ArrayFill(5), Instr.ArrayCopy(5, 6), Instr.ArrayInitData(5, 8), Instr.ArrayInitElem(5, 8),
            Instr.RefTest(target), Instr.RefTest(source), Instr.RefCast(target), Instr.RefCast(source),
            Instr.BrOnCast(4, source, target), Instr.BrOnCast(4, source, target, onFailure = true),
            Instr.AnyConvertExtern, Instr.ExternConvertAny, Instr.RefI31, Instr.I31GetS, Instr.I31GetU,
        )
        val code = ExecutableBody(FrozenInstructions.Builder().freeze(ops))
        assertEquals(31, code.size)
        for (sub in ops.indices) {
            val op = code[sub]
            assertFalse(op.needsRuntime)
            assertEquals((sub shl 8) or 0xFB, op.opcode)
            assertEquals(0xFB, op.primaryOpcode)
            assertEquals(sub, op.subOpcode)
            val immediate = when (sub) {
                0, 1, in 6..10 -> 5
                in 2..5 -> 3
                18, 19 -> 8
                24, 25 -> 4
                else -> 0
            }
            assertEquals(immediate, op.immediate, "sub-opcode $sub")
        }
    }

    @Test
    fun referenceChecksExposeNullabilityAndControlEffects() {
        val source = RefType(HeapType.Any, nullable = true)
        val target = RefType(HeapType.I31, nullable = false)
        val branches = listOf(
            Instr.BrOnNull(3), Instr.BrOnNonNull(3),
            Instr.BrOnCast(3, source, target), Instr.BrOnCast(3, source, target, onFailure = true),
        )
        for (branch in branches) {
            val op = lower(branch)
            assertFalse(op.needsRuntime)
            assertTrue(op.changesControl)
            assertEquals(3, op.immediate)
        }
        val checks = listOf(Instr.RefTest(target), Instr.RefTest(source), Instr.RefCast(target), Instr.RefCast(source))
        for ((i, check) in checks.withIndex()) {
            val op = lower(check)
            assertFalse(op.needsRuntime || op.changesControl)
            assertEquals((20 + i) shl 8 or 0xFB, op.opcode)
            assertEquals(check is Instr.RefCast, op.mayTrap)
        }
        assertTrue(lower(Instr.Unreachable).mayTrap)
        assertFalse(lower(Instr.Nop).needsRuntime)
    }

    @Test
    fun allCallFormsCheckpointAndKeepTheirOperands() {
        val calls = listOf(
            Instr.Call(21), Instr.CallIndirect(2, 1), Instr.Call(21, tail = true),
            Instr.CallIndirect(2, 1, tail = true), Instr.CallRef(2), Instr.CallRef(2, tail = true),
        )
        for (call in calls) {
            val op = lower(call)
            assertTrue(op.callCheckpoint)
            assertTrue(op.changesControl)
            assertFalse(op.needsRuntime)
            assertEquals(if (call is Instr.Call) 21 else 2, op.immediate)
            if (call is Instr.CallIndirect) assertEquals(1, op.tableIndex)
        }
        val wide = lower(Instr.CallIndirect(2, 4096, tail = true))
        assertTrue(wide.needsRuntime && wide.callCheckpoint && wide.changesControl)
        val packed = lower(Instr.CallIndirect(128, 4095))
        assertEquals(4095, packed.tableIndex)
        assertEquals(128, packed.immediate)
        assertFalse(lower(Instr.Br(0)).callCheckpoint)
    }

    @Test
    fun wideOperandsExitBeforeTheAccessAndRetainTheTrapLocation(): Unit = runBlocking {
        assertTrue(lower(Instr.Store(0x36, 0, 0uL, 4096)).needsRuntime)
        for (op in io.heapy.kwasm.binary.AtomicOperator.entries) {
            val plain = lower(Instr.Atomic(op))
            assertTrue(plain.needsRuntime, op.mnemonic)
            assertEquals(op.subOpcode, plain.subOpcode)
            if (!op.acceptsOrder) continue
            assertEquals(io.heapy.kwasm.binary.AtomicOrder.SequentiallyConsistent, plain.atomicOrder)
            val order = io.heapy.kwasm.binary.AtomicOrder.AcquireRelease
            val ordered = lower(Instr.Atomic(op, explicitOrder = order))
            assertTrue(ordered.needsRuntime)
            assertEquals(order, ordered.atomicOrder)
        }
        val load = Instr.Load(0x28, 2, 1uL shl 32)
        assertTrue(lower(load).needsRuntime)
        val module = ModuleBuilder().apply {
            memories += Memory(MemoryType(Limits(1u, null, indexType = IndexType.I64)))
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(Instr.I64Const(0L), load))
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        for (config in dispatchModes) {
            val store = Store(config)
            try {
                val guest = Instance(store, module, ResolvedImports())
                val trap = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0) }
                assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
                assertEquals(1, trap.guestStack.single().instructionIndex)
                assertEquals(config.initialFuel - 2, store.fuel)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun bulkMemoryOperationsConsumeEachSourceInstructionOnce(): Unit = runBlocking {
        val body = listOf(
            Instr.RefNull(HeapType.Extern), Instr.RefIsNull, Instr.Drop(),
            Instr.I32Const(8), Instr.I32Const(42), Instr.Store(0x36, 2, 8u, 1),
            Instr.I32Const(0), Instr.I32Const(16), Instr.I32Const(4), Instr.MemoryCopy(0, 1),
            Instr.I32Const(0), Instr.Load(0x28, 2, 0u),
        )
        val module = ModuleBuilder().apply {
            repeat(2) { memories += Memory(MemoryType(Limits(1u, null))) }
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(0, emptyList(), body)
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        assertFalse(lower(body[9]).needsRuntime)
        for (config in dispatchModes) {
            val store = Store(config)
            try {
                val guest = Instance(store, module, ResolvedImports())
                assertEquals(listOf(Value.I32(42)), guest.invokeFunction(0))
                assertEquals(config.initialFuel - body.size, store.fuel)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun failedBulkCopyPublishesItsOwnPcAndLeavesTheDestinationIntact(): Unit = runBlocking {
        val body = listOf(
            Instr.I32Const(0), Instr.I32Const(65_535), Instr.I32Const(2), Instr.MemoryCopy(0, 1),
            Instr.I32Const(1), Instr.Drop(),
        )
        val module = ModuleBuilder().apply {
            repeat(2) { memories += Memory(MemoryType(Limits(1u, null))) }
            types += FuncType(emptyList(), emptyList())
            functions += Function(0, emptyList(), body)
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        for (config in dispatchModes) {
            val store = Store(config)
            val guest = Instance(store, module, ResolvedImports())
            guest.memories[0].store(0L, byteArrayOf(42))
            val failure = assertFailsWith<WasmTrap> { guest.invokeFunction(0) }
            assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, failure.kind)
            assertEquals(3, failure.guestStack.single().instructionIndex)
            assertEquals(config.initialFuel - 4, store.fuel)
            assertEquals(42, guest.memories[0].loadByte(0))
        }
    }

    private val dispatchModes = listOf(
        StoreConfig(fuelEnabled = true, initialFuel = 100),
        StoreConfig(fuelEnabled = true, initialFuel = 100, checkpointInterval = 1),
        StoreConfig(fuelEnabled = true, initialFuel = 100, instructionCosts = InstructionCostTable { 1L }),
    )
}
