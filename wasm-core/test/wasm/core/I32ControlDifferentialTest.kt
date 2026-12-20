package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32ControlDifferentialTest {
    @Test
    fun boundedProgramsMatchTheScalarDispatcher(): Unit = runBlocking {
        checkI32Programs(0 until 128)
    }

    @Test
    fun loopArgumentsAndLiveAliasesMatchSingleStepping(): Unit = runBlocking {
        checkI32Joins(0 until 64)
    }
}

/** Four mutable locals and a fifth, strictly decreasing loop counter. Every edge carries two results. */
internal suspend fun checkI32Joins(seeds: IntRange) {
    val scalar = StoreConfig(fuelEnabled = true, initialFuel = 10_000, instructionCosts = InstructionCostTable { 1L })
    for (seed in seeds) {
        val random = Random(seed)
        val module = random.loopWithArguments()
        val arguments = List(4) { Value.I32(random.nextInt()) } + Value.I32(random.nextInt(1, 6))
        val reference = I32Fixtures.instance(module, scalar)
        val expected = reference.invokeFunction(0, arguments)
        val metered = I32Fixtures.instance(module, scalar.copy(instructionCosts = null))
        assertEquals(expected, metered.invokeFunction(0, arguments), "seed=$seed")
        assertEquals(reference.store.fuel, metered.store.fuel, "seed=$seed")
        val ordinary = I32Fixtures.instance(module, I32Fixtures.observed)
        assertEquals(expected, ordinary.invokeFunction(0, arguments), "seed=$seed")
        for (mode in CheckpointMode.entries) {
            val guest = I32Fixtures.instance(module, StoreConfig(checkpointMode = mode))
            val context = "seed=$seed mode=$mode"
            assertEquals(expected, guest.invokeFunction(0, arguments), context)
            assertEquals(1, guest.store.code.registers.programs, context)
            if (mode == CheckpointMode.Enabled) {
                assertEquals(ordinary.store.meter.remaining, guest.store.meter.remaining, context)
            }
        }
    }
}

private fun Random.loopWithArguments(): Module {
    fun read() = LocalGet(nextInt(4))
    fun input() = if (nextBoolean()) read() else I32Const(nextInt())
    fun op() = Numeric(if (nextBoolean()) nextInt(0x6a, 0x6d) else nextInt(0x71, 0x79))
    val single = BlockType.Single(ValType.I32)
    val prefix = nextBoolean()
    val loop = buildList {
        add(LocalSet(1))
        add(LocalSet(0))
        // The extra values below the two results are discarded by a taken branch.
        repeat(nextInt(4)) { add(read()) }
        val count = nextInt(3, 10)
        repeat(count) {
            when (nextInt(5)) {
                0 -> add(Block(single, listOf(read(), input(), read(), BrIf(0), op())))
                1 -> {
                    add(read())
                    add(If(single, listOf(input(), LocalTee(nextInt(4))), listOf(input())))
                }
                2 -> {
                    add(input())
                    add(input())
                    add(read())
                    add(if (nextBoolean()) Instr.Select else Instr.SelectT(listOf(ValType.I32)))
                }
                3 -> {
                    add(input())
                    add(Numeric(nextInt(0x67, 0x6a)))
                }
                else -> add(read())
            }
            if (nextBoolean()) add(LocalTee(nextInt(4)))
            if (nextBoolean()) {
                add(input())
                add(LocalSet(nextInt(4)))
            }
        }
        repeat(count - 2) {
            add(op())
            if (nextBoolean()) add(LocalTee(nextInt(4)))
        }
        add(LocalGet(4))
        add(I32Const(1))
        add(Numeric(0x6b))
        add(LocalTee(4))
        if (nextBoolean()) add(BrTable(intArrayOf(1), 0)) else {
            add(BrIf(0))
            add(Br(1))
        }
    }
    return validatedModule {
        val pair = listOf(ValType.I32, ValType.I32)
        types += FuncType(List(5) { ValType.I32 }, pair)
        types += FuncType(pair, pair)
        functions += Function(0, emptyList(), buildList {
            if (prefix) add(LocalGet(3))
            add(LocalGet(0))
            add(LocalGet(1))
            add(Loop(BlockType.TypeIndex(1), loop))
            if (prefix) add(Numeric(0x6a))
        })
    }
}

/**
 * Unmetered execution is restricted to this grammar. Every recursive call
 * decrements a positive parameter. All back edges go through the same
 * decrement and zero check, and only that check writes the loop counter.
 */
internal suspend fun checkI32Programs(seeds: IntRange) {
    for (seed in seeds) {
        val random = Random(seed)
        val depth = random.nextInt(1, 13)
        val module = random.program()
        val config = StoreConfig(
            checkpointInterval = when (seed % 3) {
                0 -> 16_384
                1 -> random.nextInt(1, 240)
                else -> random.nextInt(241, 1_024)
            },
            limits = when (seed % 7) {
                0 -> ExecutionLimits(maxFrames = random.nextInt(1, depth + 1))
                1 -> ExecutionLimits(maxValueStackSlots = random.nextInt(3, depth + 4))
                // One parameter and three declared locals per call.
                2 -> ExecutionLimits(maxLocalStackSlots = random.nextInt(4, 4 * (depth + 1)))
                else -> ExecutionLimits()
            },
        )
        val context = "seed=$seed depth=$depth interval=${config.checkpointInterval} limits=${config.limits}"
        // A custom cost table also disables grouping in the linear interpreter.
        val scalarConfig = config.copy(
            fuelEnabled = true, initialFuel = 100_000, instructionCosts = InstructionCostTable { 1L },
        )
        val scalar = Instance(Store(scalarConfig), module, ResolvedImports())
        val expected = scalar.outcome(depth)
        assertEquals(0, scalar.store.code.registers.usedWords, context)
        val memory = scalar.memories.single().load(0, 64)
        val metered = Instance(Store(scalarConfig.copy(instructionCosts = null)), module, ResolvedImports())
        assertEquals(expected, metered.outcome(depth), "$context metered")
        assertEquals(scalar.store.fuel, metered.store.fuel, context)
        assertContentEquals(memory, metered.memories.single().load(0, 64), context)
        // The listener disables the register plan without changing checkpoint intervals.
        val observed = Instance(Store(config.copy(listener = object : ExecutionListener {})), module, ResolvedImports())
        assertEquals(expected, observed.outcome(depth), context)
        assertContentEquals(memory, observed.memories.single().load(0, 64), context)
        assertEquals(0, observed.store.code.registers.usedWords, context)
        for (mode in CheckpointMode.entries) {
            val guest = Instance(Store(config.copy(checkpointMode = mode)), module, ResolvedImports())
            assertEquals(expected, guest.outcome(depth), "$context mode=$mode")
            assertContentEquals(memory, guest.memories.single().load(0, 64), "$context mode=$mode")
            assertTrue(guest.store.code.registers.usedWords > 0, "missing plan for $context")
            if (mode == CheckpointMode.Enabled) {
                assertEquals(observed.store.meter.remaining, guest.store.meter.remaining, context)
            }
        }
    }
}

private data class Outcome(
    val values: List<Value>? = null,
    val trap: TrapKind? = null,
    val trace: List<GuestStackFrame> = emptyList(),
)

private suspend fun Instance.outcome(depth: Int): Outcome = try {
    Outcome(values = invoke("run", listOf(Value.I32(depth))))
} catch (trap: WasmTrap) {
    Outcome(trap = trap.kind, trace = trap.guestStack)
}

private fun Random.program(): Module {
    fun read(index: Int) = LocalGet(index)
    fun write(index: Int) = LocalSet(index)
    fun op() = Numeric(if (nextBoolean()) nextInt(0x6a, 0x6d) else nextInt(0x71, 0x79))
    fun mix(): List<Instr> = listOf(read(2), I32Const(nextInt()), op(), write(2))
    val blocks = nextInt(1, 6)
    // The table can leave any of the nested blocks, repeat the loop, or leave it.
    fun target() = nextInt(blocks + 2)
    var dispatch: List<Instr> = listOf(
        read(2), I32Const(nextInt(1, 8)), Numeric(0x71),
        BrTable(IntArray(nextInt(0, 9)) { target() }, target()),
    )
    repeat(blocks) { level ->
        val branch = if (nextBoolean()) {
            listOf(read(2), I32Const(nextInt()), Numeric(nextInt(0x46, 0x50)), BrIf(nextInt(blocks - level + 2)))
        } else {
            listOf(read(2), I32Const(1), Numeric(0x71), If(BlockType.Empty, mix() + Br(1), mix()))
        }
        dispatch = listOf(Block(BlockType.Empty, branch + dispatch)) + mix()
    }
    val offset = nextInt(4).toULong()
    val address = nextInt(56)
    val load = Instr.Load(listOf(0x28, 0x2c, 0x2d, 0x2e, 0x2f).random(this), 0, offset)
    val store = Instr.Store(listOf(0x36, 0x3a, 0x3b).random(this), 0, offset)
    val iteration = listOf(
        read(1), I32Const(1), Numeric(0x6b), LocalTee(1), Numeric(0x45), BrIf(1),
        read(3), read(2), store, read(3), load, write(2),
    ) + dispatch + listOf(Br(0))
    val base = when (nextInt(4)) {
        0 -> listOf(I32Const(-1), write(3), Block(BlockType.Single(ValType.I32), listOf(read(3), load)))
        1 -> listOf(I32Const(65_536), read(2), store, read(2))
        else -> listOf(read(2))
    }
    val body = listOf(
        I32Const(nextInt(2, 17)), write(1),
        read(0), I32Const(nextInt()), op(), write(2),
        I32Const(address), write(3),
        Block(BlockType.Empty, listOf(Loop(BlockType.Empty, iteration))),
        read(0),
        If(
            BlockType.Single(ValType.I32),
            listOf(
                read(2), Block(BlockType.Empty, listOf(read(2), BrIf(0)) + mix()),
                read(0), I32Const(1), Numeric(0x6b), Call(0), op(),
            ),
            base,
        ),
    )
    return validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        memories += Memory(MemoryType(Limits(1u, 1u)))
        functions += Function(0, List(3) { ValType.I32 }, body)
        exports += Export("run", ExportDesc.Function(0))
    }
}
