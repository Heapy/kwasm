package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.I32Fixtures.recursive
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class I32ProgramTest {
    @Test
    fun shortFuelSliceSkipsPlanningAndDivisionReplaysTheExactTrap(): Unit = runBlocking {
        val metered = instance(recursive(), StoreConfig(fuelEnabled = true, initialFuel = 3))
        assertEquals(TrapKind.OUT_OF_FUEL, assertFailsWith<OutOfFuel> { metered.invokeI32(3, 0) }.kind)
        assertEquals(0, metered.store.code.registers.usedWords)
        val division = instance(
            module(
                parameters = 1,
                body = listOf(Loop(BlockType.Single(ValType.I32), listOf(I32Const(10), LocalGet(0), Numeric(0x6d)))),
            ),
        )
        assertEquals(listOf(Value.I32(5)), division.invokeI32(2))
        assertEquals(TrapKind.INTEGER_DIVIDE_BY_ZERO, assertFailsWith<ExecutionTrap> { division.invokeI32(0) }.kind)
        assertEquals(1, division.store.code.registers.programs)
    }

    @Test
    fun aRunningLoopPublishesItsCallersForPauseSnapshotAndRestore(): Unit = runBlocking {
        withTimeout(10_000) {
            val module = module(
                parameters = 1,
                locals = 1,
                pages = 1u,
                body = listOf(
                    LocalGet(0),
                    If(
                        BlockType.Single(ValType.I32),
                        listOf(LocalGet(0), LocalGet(0), I32Const(1), Numeric(0x6b), Call(0), Numeric(0x6a)),
                        listOf(
                            Loop(
                                BlockType.Empty,
                                listOf(
                                    LocalGet(1), I32Const(1), Numeric(0x6a), LocalSet(1),
                                    I32Const(0), Instr.Load(0x2d, 0, 0u), Numeric(0x45), BrIf(0),
                                ),
                            ),
                            LocalGet(1),
                        ),
                    ),
                ),
            )
            val fast = instance(module)
            val store = fast.store
            val invocation = async(Dispatchers.Default) { fast.invokeI32(4) }
            var snapshot: RuntimeStoreSnapshot
            while (true) {
                store.status.first { it == StoreStatus.Running }
                val pause = store.controller.requestPause()
                pause.awaitPaused()
                store.awaitSnapshotCapturable()
                snapshot = store.captureSnapshotState(fast)
                // Racing startup may stop at entry or an earlier call. Resume
                // until we reach the backedge in the innermost active frame.
                if (snapshot.frames.last().controls.last().kind == ControlKind.Loop) {
                    fast.memories.single().storeByte(0, 1)
                    pause.resume()
                    break
                }
                pause.resume()
            }
            assertEquals(5, snapshot.frames.size)
            assertEquals((4 downTo 1).map { Value.I32(it) }, snapshot.valueStack())
            assertEquals(listOf(0, 1, 2, 3, 4), snapshot.frames.map { it.stackBase })
            val frame = snapshot.frames.last()
            assertEquals(listOf(2, 1, 0), frame.controls.map { it.pc })
            val iterations = (frame.locals().last() as Value.I32).v
            assertTrue(iterations > 0)
            val expected = listOf(Value.I32(10 + iterations + 1))
            assertEquals(expected, invocation.await())
            assertTrue(store.code.registers.usedWords > 0)
            val restored = instance(module)
            restored.store.restoreSnapshotState(restored, snapshot)
            restored.memories.single().storeByte(0, 1)
            assertEquals(expected, restored.resume())
        }
    }

    @Test
    fun cancellationAtABackedgePoisonsTheStore(): Unit = runBlocking {
        val fast = instance(counter())
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(100) { fast.invokeI32() }
        }
        assertTrue(fast.store.code.registers.usedWords > 0)
        assertTrue(fast.store.poisoned)
        assertFailsWith<PoisonedStoreException> { fast.invokeI32() }
    }

    @Test
    fun generatedIntegerLoopsMatchSingleInstructionExecution(): Unit = runBlocking {
        // A custom cost table forces the scalar dispatcher, even when the
        // linear interpreter could also group some of these instructions.
        val scalar = StoreConfig(
            fuelEnabled = true, initialFuel = 100_000,
            instructionCosts = InstructionCostTable { 1L },
        )
        val random = Random(31_209)
        val operations = (0x46..0x4f) + (0x6a..0x6c) + (0x71..0x78)
        repeat(64) { case ->
            fun operand(): Instr =
                if (random.nextBoolean()) LocalGet(random.nextInt(1, 5)) else I32Const(random.nextInt())
            fun operation(): Numeric = Numeric(operations.random(random))
            val body = mutableListOf<Instr>()
            repeat(10) {
                val dest = random.nextInt(1, 5)
                body += listOf(operand(), operand(), operation())
                when (random.nextInt(4)) {
                    0 -> body += listOf(operand(), operand(), Instr.Select)
                    1 -> body += listOf(operand(), operand(), operation(), operation())
                    2 -> body += If(
                        BlockType.Single(ValType.I32),
                        listOf(operand(), operand(), operation()),
                        listOf(operand()),
                    )
                    else -> body += listOf(LocalTee(dest), LocalGet(dest), operation())
                }
                body += LocalSet(dest)
                val address = I32Const(random.nextInt(60))
                body += listOf(address, LocalGet(dest), Instr.Store(0x36, 0, 0u))
                body += listOf(address, Instr.Load(0x2e, 0, 1u), LocalSet(random.nextInt(1, 5)))
            }
            body += listOf(LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0))
            val module = module(
                parameters = 3, locals = 2, pages = 1u,
                body = listOf(Loop(BlockType.Empty, body), LocalGet(1), LocalGet(2), Numeric(0x73)),
            )
            val args = intArrayOf(random.nextInt(1, 9), random.nextInt(), random.nextInt())
            val reference = instance(module, scalar)
            val expected = reference.invokeI32(*args)
            val bytes = reference.memories.single().load(0, 64)
            for (config in listOf(
                StoreConfig(), StoreConfig(checkpointInterval = random.nextInt(1, 170)),
                StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent),
            )) {
                val guest = instance(module, config)
                assertEquals(expected, guest.invokeI32(*args), "case $case, $config")
                assertContentEquals(bytes, guest.memories.single().load(0, 64), "case $case, $config")
                if (config.checkpointMode == CheckpointMode.Enabled) {
                    val traced = instance(module, observed.copy(checkpointInterval = config.checkpointInterval))
                    assertEquals(expected, traced.invokeI32(*args))
                    assertEquals(
                        traced.store.meter.remaining, guest.store.meter.remaining,
                        "countdown for case $case, $config",
                    )
                }
                assertTrue(guest.store.code.registers.usedWords > 0)
            }
        }
    }

    private fun counter(): Module = module(
        locals = 1,
        pages = 1u,
        body = listOf(
            Block(
                BlockType.Empty,
                listOf(
                    Loop(
                        BlockType.Empty,
                        listOf(
                            LocalGet(0), I32Const(1), Numeric(0x6a), LocalSet(0),
                            I32Const(0), Instr.Load(0x2d, 0, 0u), BrIf(1), Br(0),
                        ),
                    ),
                ),
            ),
            LocalGet(0),
        ),
    )
}
