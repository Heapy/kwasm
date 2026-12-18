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
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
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
        assertEquals(0, scalar.store.code.i32.usedWords, context)
        val memory = scalar.memories.single().load(0, 64)
        // The listener disables the integer plan without changing fuel accounting.
        val observed = Instance(Store(config.copy(listener = object : ExecutionListener {})), module, ResolvedImports())
        assertEquals(expected, observed.outcome(depth), context)
        assertContentEquals(memory, observed.memories.single().load(0, 64), context)
        assertEquals(0, observed.store.code.i32.usedWords, context)
        for (mode in CheckpointMode.entries) {
            val guest = Instance(Store(config.copy(checkpointMode = mode)), module, ResolvedImports())
            assertEquals(expected, guest.outcome(depth), "$context mode=$mode")
            assertContentEquals(memory, guest.memories.single().load(0, 64), "$context mode=$mode")
            assertTrue(guest.store.code.i32.usedWords > 0, "missing plan for $context")
            if (mode == CheckpointMode.Enabled) {
                assertEquals(observed.store.instructionsUntilCheckpoint, guest.store.instructionsUntilCheckpoint, context)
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
} catch (trap: ExecutionTrap) {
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
    return ModuleBuilder().apply {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        memories += Memory(MemoryType(Limits(1u, 1u)))
        functions += Function(0, List(3) { ValType.I32 }, body)
        exports += Export("run", ExportDesc.Function(0))
    }.build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)).also(ModuleValidator::validate)
}
