package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Instr.Simd
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.SimdImmediate
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class VectorRegisterTest {
    private val v = ValType.V128
    private val i = ValType.I32
    private val config = StoreConfig(fuelEnabled = true, initialFuel = 10_000)
    private val stepped = InstructionCostTable { 1L }
    private val data = ByteArray(128) { (it * 73 + 37).toByte() }
    private fun op(code: Int) = checkNotNull(SimdOperator.fromCode(code))
    private fun plain(code: Int) = checkNotNull(op(code).plain)
    private fun load(offset: ULong = 0u) = Simd.Memory(op(0), 0, 0, offset)
    private fun store(offset: ULong = 0u) = Simd.Memory(op(11), 0, 0, offset)

    private fun SimdOperator.example(): Simd = when (immediate) {
        SimdImmediate.NONE -> checkNotNull(plain)
        SimdImmediate.CONSTANT -> Simd.Constant(0x1234_5678_89ab_cdefL, -19)
        SimdImmediate.SHUFFLE -> Simd.Shuffle(0x1f00_0718_1115_030aL, 0x0112_0e03_0700_1716L)
        SimdImmediate.LANE -> Simd.Lane(this, laneCount - 1)
        SimdImmediate.MEMORY, SimdImmediate.MEMORY_LANE -> Simd.Memory(this, 0, 0, 3u, laneCount - 1)
    }

    private fun argument(type: ValType, index: Int): Value = when (type) {
        i -> Value.I32(29)
        ValType.I64 -> Value.I64(-0x7fff_0000_7fff_0123L)
        ValType.F32 -> Value.F32(-17.75f)
        ValType.F64 -> Value.F64(-1234.125)
        v -> Value.V128(data.copyOfRange(index * 16, index * 16 + 16))
        else -> error("invalid argument")
    }

    @Test
    fun everyVectorOpcodeRunsInTheRegisterLoopAndMatchesStepping(): Unit = runBlocking {
        val program = validatedModule(ModuleFeatures(halfPrecision = true)) {
            memories += Memory(MemoryType(Limits(1u, null)))
            for (op in SimdOperator.entries) {
                val params = if (op.memoryBytes == 0) op.inputs else listOf(i) + op.inputs
                types += FuncType(params, listOfNotNull(op.result))
                functions += Function(types.lastIndex, emptyList(), params.indices.map(::LocalGet) + op.example())
            }
        }
        val fast = instance(program, config)
        val slow = instance(program, config.copy(instructionCosts = stepped))
        fast.memories[0].store(0, data)
        slow.memories[0].store(0, data)
        for ((index, op) in SimdOperator.entries.withIndex()) {
            val args = program.functionType(index).params.mapIndexed { n, type -> argument(type, n) }
            val label = op.mnemonic
            val plan = assertNotNull(program.planRegisterBody(
                index, program.functions[index].body, ControlKind.Function, null, false,
            ), label)
            plan.verifyStackMaps(program, index)
            assertTrue(plan.vectors, label)
            assertEquals(4 * plan.stride, plan.frameWords, label)
            val expected = slow.invokeFunction(index, args)
            val actual = fast.invokeFunction(index, args)
            assertEquals(expected, actual, label)
            assertEquals(index + 1L, fast.store.registerEntries, label)
            assertEquals(slow.store.fuel, fast.store.fuel, label)
            if (op.memoryBytes != 0) {
                assertContentEquals(slow.memories[0].load(0, data.size), fast.memories[0].load(0, data.size), label)
            }
        }
        assertEquals(SimdOperator.entries.size.toLong(), fast.store.registerEntries)
        assertEquals(0L, fast.store.registerExits)
        assertEquals(0L, slow.store.registerEntries)
        fast.store.cancel()
        slow.store.cancel()
    }

    @Test
    fun successfulVectorAccessKeepsMaterializedResultsAsWellAsFaultAliases() = runBlocking {
        val prefix = listOf(i, v, ValType.F32, ValType.F64, v, ValType.I64)
        val operations = SimdOperator.entries.filter { it.memoryBytes != 0 }
        val program = validatedModule {
            memories += Memory(MemoryType(Limits(1u, null)))
            for (op in operations) {
                val params = prefix + i + op.inputs
                types += FuncType(params, prefix + listOfNotNull(op.result))
                functions += Function(types.lastIndex, emptyList(), params.indices.map(::LocalGet) + op.example())
            }
        }
        val fast = instance(program, config)
        val slow = instance(program, config.copy(instructionCosts = stepped))
        try {
            for ((index, op) in operations.withIndex()) {
                fast.memories[0].store(0, data)
                slow.memories[0].store(0, data)
                val args = program.functionType(index).params.mapIndexed { n, type -> argument(type, n) }
                val result = fast.invokeFunction(index, args)
                assertEquals(args.take(prefix.size), result.take(prefix.size), op.mnemonic)
                assertEquals(slow.invokeFunction(index, args), result, op.mnemonic)
                assertEquals(index + 1L, fast.store.registerEntries, op.mnemonic)
                assertEquals(slow.store.fuel, fast.store.fuel, op.mnemonic)
                assertContentEquals(slow.memories[0].load(0, data.size), fast.memories[0].load(0, data.size))
            }
            assertEquals(0L, fast.store.registerExits)
        } finally {
            fast.store.cancel()
            slow.store.cancel()
        }
    }

    private fun mixer(): Module = validatedModule {
        memories += Memory(MemoryType(Limits(1u, null)))
        globals += Global(GlobalType(v, Mutability.VAR), listOf(Simd.Constant(-9, 41)))
        types += FuncType(listOf(i), listOf(v, i))
        types += FuncType(listOf(v), listOf(v))
        functions += Function(0, listOf(v), listOf(
            Instr.GlobalGet(0),
            Instr.Loop(BlockType.TypeIndex(1), listOf(
                LocalSet(1),
                LocalGet(0), LocalGet(0), load(), LocalGet(0), load(64u), plain(0xae),
                LocalTee(1), store(128u), LocalGet(1), Instr.GlobalSet(0),
                LocalGet(1), LocalGet(0), I32Const(16), Numeric(0x6b), LocalTee(0), BrIf(0),
            )),
            LocalGet(0),
        ))
    }

    private fun memoryGuest(module: Module, cfg: StoreConfig): Instance = instance(module, cfg).also {
        it.memories[0].store(0, data)
    }

    @Test
    fun everyFuelPrefixPreservesTheOriginalPcAllLiveBitsMemoryAndGlobals(): Unit = runBlocking {
        withTimeout(60_000) {
            val module = mixer()
            val args = listOf(Value.I32(48))
            val run = memoryGuest(module, config.copy(instructionCosts = stepped))
            val expected = run.invokeFunction(0, args)
            val output = run.memories[0].load(128, 64)
            val cost = config.initialFuel - run.store.fuel
            assertEquals(54L, cost)
            run.store.cancel()
            var exits = 0L
            var reentries = 0L
            for (fuel in 0L until cost) {
                val cfg = config.copy(initialFuel = fuel, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
                    canonicalizeNaNs = true)
                val slow = memoryGuest(module, cfg.copy(instructionCosts = stepped))
                val fast = memoryGuest(module, cfg)
                val oracle = async { slow.invokeFunction(0, args) }
                val result = async { fast.invokeFunction(0, args) }
                slow.store.awaitSnapshotCapturable()
                fast.store.awaitSnapshotCapturable()
                val a = slow.store.captureSnapshotState(slow)
                val b = fast.store.captureSnapshotState(fast)
                val label = "fuel=$fuel"
                assertEquals(a.frames.single().controls.map { it.pc }, b.frames.single().controls.map { it.pc }, label)
                assertEquals(a.frames.single().locals(), b.frames.single().locals(), label)
                assertEquals(a.valueStack(), b.valueStack(), label)
                assertEquals(a.instance.globals(), b.instance.globals(), label)
                assertContentEquals(a.instance.memories.single().bytes(), b.instance.memories.single().bytes(), label)
                assertEquals(0L, b.fuel, label)
                exits += fast.store.registerExits
                val restored = instance(module, cfg)
                restored.store.restoreSnapshotState(restored, b)
                for (guest in listOf(slow, fast, restored)) guest.store.addFuel(cost - fuel)
                assertEquals(expected, oracle.await(), label)
                assertEquals(expected, result.await(), label)
                assertEquals(expected, restored.resume(), label)
                reentries += restored.store.registerEntries
                for (guest in listOf(slow, fast, restored)) {
                    assertContentEquals(output, guest.memories[0].load(128, 64), label)
                    assertEquals(0L, guest.store.fuel, label)
                    guest.store.cancel()
                }
            }
            assertTrue(exits > 0)
            assertTrue(reentries > 0)
        }
    }

    @Test
    fun aFaultPublishesThePreStoreStateAndLeavesTheLastByteUntouched(): Unit = runBlocking {
        val module = validatedModule {
            memories += Memory(MemoryType(Limits(1u, null)))
            types += FuncType(listOf(v, i), listOf(v))
            functions += Function(0, emptyList(), listOf(
                LocalGet(0), Simd.Constant(23, 45), LocalSet(0),
                I32Const(8), LocalGet(0), store(),
                LocalGet(1), LocalGet(0), store(1u),
            ))
        }
        val value = vector(-1, 0x7fff_0000_0000_ffffL)
        val address = Value.I32(65520)
        val args = listOf(value, address)
        val guest = memoryGuest(module, StoreConfig())
        guest.prepareCall(0, tail = false, arguments = args)
        val state = guest.store
        val frame = state.stack.frames.last()
        val plan = assertNotNull(state.code.registers.plan(frame, frame.controls.last()))
        assertFalse(plan.execute(state, frame))
        assertEquals(8, frame.controls.last().pc)
        assertEquals(listOf(value, address, vector(23, 45)), state.stack.values.toList())
        assertEquals(vector(23, 45), state.stack.locals[0])
        assertContentEquals(vector(23, 45).bytes, guest.memories[0].load(8, 16))
        assertContentEquals(ByteArray(16), guest.memories[0].load(65520, 16))
        state.cancel()

        val fast = memoryGuest(module, config)
        val slow = memoryGuest(module, config.copy(instructionCosts = stepped))
        for (addr in listOf(65519, 65520, -1)) {
            val inputs = listOf(value, Value.I32(addr))
            if (addr == 65519) {
                assertEquals(slow.invokeFunction(0, inputs), fast.invokeFunction(0, inputs))
            } else {
                val expected = assertFailsWith<ExecutionTrap> { slow.invokeFunction(0, inputs) }
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeFunction(0, inputs) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
            }
            assertEquals(slow.store.fuel, fast.store.fuel)
            assertContentEquals(slow.memories[0].load(65520, 16), fast.memories[0].load(65520, 16))
        }
        assertEquals(2L, fast.store.registerExits)
        fast.store.cancel()
        slow.store.cancel()
    }

    @Test
    fun aLoopAboveReferencesAndOverlappingTableArgumentsPreserveBothWords(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(v, v, i), listOf(v, v))
            types += FuncType(listOf(v, v), listOf(v, v))
            types += FuncType(emptyList(), listOf(v, v))
            functions += Function(0, listOf(v, v), listOf(
                Instr.RefNull(HeapType.Extern), LocalGet(0), LocalGet(1),
                Instr.Loop(BlockType.TypeIndex(1), listOf(
                    LocalSet(3), LocalSet(4), LocalGet(3), LocalGet(4),
                    LocalGet(2), I32Const(1), Numeric(0x6b), LocalTee(2), BrIf(0),
                )),
                LocalSet(3), LocalSet(4), Instr.Drop(), LocalGet(3), LocalGet(4),
            ))
            functions += Function(0, emptyList(), listOf(
                Instr.Block(BlockType.TypeIndex(2), listOf(
                    Simd.Constant(31, 99), LocalGet(1), LocalGet(0), LocalGet(2), Instr.Select,
                    LocalGet(1), LocalGet(2), Instr.BrTable(intArrayOf(0), 0),
                )),
            ))
        }
        val fast = instance(program, config)
        val slow = instance(program, config.copy(instructionCosts = stepped))
        for (function in 0..1) for (choice in 1..4) {
            val args = listOf(vector(0, 123), vector(0, -987), Value.I32(if (function == 0) choice else choice - 1))
            assertEquals(slow.invokeFunction(function, args), fast.invokeFunction(function, args))
            assertEquals(slow.store.fuel, fast.store.fuel)
        }
        assertEquals(2, fast.store.codeCacheStats().registerPrograms)
        assertEquals(8L, fast.store.registerEntries)
        fast.store.cancel()
        slow.store.cancel()
    }

    @Test
    fun recursiveFramesUseFourBanksAndRejectOversizedPlansBeforeAllocation(): Unit = runBlocking {
        fun recursive(locals: Int, trap: Boolean) = validatedModule {
            types += FuncType(listOf(v, i), listOf(v))
            memories += Memory(MemoryType(Limits(1u, null)))
            functions += Function(0, List(locals) { v }, listOf(
                LocalGet(1), Instr.If(BlockType.Single(v), listOf(
                    LocalGet(0), LocalGet(0), Simd.Constant(3, -17), plain(0xae),
                    LocalGet(1), I32Const(1), Numeric(0x6b), Instr.Call(0), plain(0xae),
                ), if (trap) listOf(I32Const(-1), load()) else listOf(LocalGet(0))),
            ))
        }
        val args = listOf(vector(-111, 1267), Value.I32(7))
        for (trap in listOf(false, true)) for (locals in listOf(1, 64)) {
            val module = recursive(locals, trap)
            val fast = instance(module, config)
            val slow = instance(module, config.copy(instructionCosts = stepped))
            val plan = assertNotNull(module.planRegisterBody(0, module.functions[0].body, ControlKind.Function, null, false))
            assertTrue(plan.recursive)
            assertEquals(locals == 64, plan.frameWords * 128 > MAX_REGISTER_PLAN_WORDS_PER_STORE)
            if (trap) {
                val expected = assertFailsWith<ExecutionTrap> { slow.invokeFunction(0, args) }
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeFunction(0, args) }
                assertEquals(expected.guestStack, actual.guestStack)
                assertEquals(expected.kind, actual.kind)
            } else assertEquals(slow.invokeFunction(0, args), fast.invokeFunction(0, args))
            assertEquals(slow.store.fuel, fast.store.fuel)
            assertEquals(if (locals == 64) 0 else (plan.frameWords + 1) * 128 * 4, fast.store.codeCacheStats().registerScratchBytes)
            assertEquals(if (locals == 64) 0L else 1L, fast.store.registerEntries)
            fast.store.cancel()
            slow.store.cancel()
        }
    }
}
