package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Function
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
import io.heapy.kwasm.ir.RegisterOp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32ArithmeticTest {
    @Test
    fun binaryOperatorsMatchTheObservedInterpreterAcrossOperandShapes(): Unit = runBlocking {
        val operands = listOf(Int.MIN_VALUE, -33, -1, 0, 1, 31, 32, Int.MAX_VALUE)
        for (opcode in (0x46..0x4f) + (0x6a..0x6c) + (0x71..0x78)) {
            val module = module(
                parameters = 2,
                locals = 1,
                body = listOf(
                    Loop(
                        BlockType.Empty,
                        listOf(
                            LocalGet(0), LocalGet(1), Numeric(opcode), LocalSet(2),
                            LocalGet(1), I32Const(Int.MIN_VALUE), Numeric(opcode), LocalSet(1),
                            I32Const(-2), LocalGet(0), Numeric(opcode), LocalGet(2), Numeric(0x73),
                            LocalGet(1), Numeric(0x73), LocalTee(0), Numeric(0x45),
                            LocalGet(0), LocalGet(1), Numeric(opcode), LocalGet(2), Instr.Select, LocalSet(0),
                        ),
                    ),
                    LocalGet(0),
                ),
            )
            val ordinary = instance(module, observed)
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                for (i in operands.indices) {
                    val a = operands[i]
                    val b = operands[operands.lastIndex - i]
                    assertEquals(ordinary.invokeI32(a, b), fast.invokeI32(a, b), "op=$opcode a=$a b=$b mode=$mode")
                }
                assertTrue(fast.store.code.registers.usedWords > 0)
            }
            assertEquals(0, ordinary.store.code.registers.usedWords)
        }
    }

    @Test
    fun pureRightOperandsCanUseTheOriginalLocalWithoutShrinkingTheStackPeak(): Unit = runBlocking {
        fun product(body: List<Instr>) = module(
            parameters = 3,
            body = listOf(Loop(BlockType.Single(ValType.I32), body)),
        )
        val nested = product(listOf(LocalGet(0), LocalGet(1), LocalGet(2), Numeric(0x6a), Numeric(0x6c)))
        val reordered = product(listOf(LocalGet(1), LocalGet(2), Numeric(0x6a), LocalGet(0), Numeric(0x6c)))
        val expected = listOf(Value.I32(35))
        for (mode in CheckpointMode.entries) {
            val left = instance(nested, StoreConfig(checkpointMode = mode))
            val right = instance(reordered, StoreConfig(checkpointMode = mode))
            assertEquals(expected, left.invokeI32(5, 3, 4))
            assertEquals(expected, right.invokeI32(5, 3, 4))
            // Both plans have the same guest peak difference. A forwarded intermediate
            // needs no extra scratch word even though its guest limit still applies.
            val shorter = right.store.code.registers.usedWords
            assertTrue(shorter > 0)
            val extra = if (USE_REGISTER_ACCUMULATOR || USE_REGISTER_SUPERINSTRUCTIONS) 0 else 1
            assertEquals(shorter + extra, left.store.code.registers.usedWords)

            val limits = ExecutionLimits(maxValueStackSlots = 2)
            val reference = instance(nested, observed.copy(limits = limits))
            val restricted = instance(nested, StoreConfig(limits = limits, checkpointMode = mode))
            val trap = assertFailsWith<ExecutionTrap> { reference.invokeI32(5, 3, 4) }
            val actual = assertFailsWith<ExecutionTrap> { restricted.invokeI32(5, 3, 4) }
            assertEquals(trap.kind, actual.kind)
            assertEquals(trap.guestStack, actual.guestStack)
        }
    }

    @Test
    fun twoConstantsDifferingByOneBitKeepTheFullComparisonSemantics(): Unit = runBlocking {
        for (different in listOf(false, true)) {
            val compare = Numeric(if (different) 0x47 else 0x46)
            val combine = Numeric(if (different) 0x71 else 0x72)
            fun match(first: Int, second: Int, local: Int = 0): Module = module(
                parameters = 2,
                body = listOf(
                    Loop(
                        BlockType.Single(ValType.I32),
                        listOf(
                            LocalGet(0), I32Const(first), compare,
                            LocalGet(local), I32Const(second), compare, combine,
                        ),
                    ),
                ),
            )
            for (shift in 0..31) {
                val first = 0x5a5a5a5a
                val second = first xor (1 shl shift)
                val program = match(first, second)
                val reference = instance(program, observed)
                for (mode in CheckpointMode.entries) {
                    val fast = instance(program, StoreConfig(checkpointMode = mode))
                    for (input in listOf(first, second, first.inv(), second.inv(), 0, Int.MIN_VALUE, -1)) {
                        assertEquals(
                            reference.invokeI32(input, 0),
                            fast.invokeI32(input, 0),
                            "bit $shift, input $input",
                        )
                        if (mode == CheckpointMode.Enabled) {
                            assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                        }
                    }
                    assertTrue(fast.store.code.registers.usedWords > 0)
                }
            }

            // Ignoring two differing bits, or assuming the same local, would accept spurious matches.
            for (program in listOf(match(0, 3), match(0, 1, local = 1), match(6, 6))) {
                val fast = instance(program)
                val reference = instance(program, observed)
                for (input in 0..7) {
                    assertEquals(reference.invokeI32(input, 1), fast.invokeI32(input, 1))
                }
            }
            val merged = instance(match(0, 1))
            val separate = instance(match(0, 3))
            assertEquals(merged.invokeI32(0, 0), separate.invokeI32(0, 0))
            assertTrue(merged.store.code.registers.usedWords in 1 until separate.store.code.registers.usedWords)
            val limits = ExecutionLimits(maxValueStackSlots = 2)
            val program = match(0, 1)
            val expected = assertFailsWith<ExecutionTrap> {
                instance(program, observed.copy(limits = limits)).invokeI32(0, 0)
            }
            val trapped = assertFailsWith<ExecutionTrap> {
                instance(program, StoreConfig(limits = limits)).invokeI32(0, 0)
            }
            assertEquals(expected.kind, trapped.kind)
            assertEquals(expected.guestStack, trapped.guestStack)
        }
    }

    @Test
    fun twoComparisonsAsAnIfConditionPreserveOtherOperandsAndTheCountdown(): Unit = runBlocking {
        val program = module(
            parameters = 2,
            body = listOf(
                Loop(
                    BlockType.Single(ValType.I32),
                    listOf(
                        LocalGet(1),
                        LocalGet(0), I32Const(8), Numeric(0x46),
                        LocalGet(0), I32Const(40), Numeric(0x46), Numeric(0x72),
                        If(BlockType.Single(ValType.I32), listOf(I32Const(2)), listOf(I32Const(5))),
                        Numeric(0x6a),
                    ),
                ),
            ),
        )
        for (interval in listOf(1, 11, 12, 13, 14, 16_384)) {
            val fast = instance(program, StoreConfig(checkpointInterval = interval))
            val reference = instance(program, observed.copy(checkpointInterval = interval))
            for (input in listOf(8, 40, 0, 32, -1)) {
                val expected = listOf(Value.I32(if (input == 8 || input == 40) 42 else 45))
                assertEquals(expected, reference.invokeI32(input, 40))
                assertEquals(expected, fast.invokeI32(input, 40))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
        }
    }

    @Test
    fun unsignedShiftAndConstantMaskKeepTheSourceBitsAndInstructionCost(): Unit = runBlocking {
        fun extract(shift: Int, mask: Int, operation: Int = 0x71) = module(
            parameters = 1,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                LocalGet(0), I32Const(shift), Numeric(0x76), I32Const(mask), Numeric(operation),
            ))),
        )

        val inputs = listOf(Int.MIN_VALUE, -1, 0, 1, 0x76543210, Int.MAX_VALUE)
        for (shift in (0..31).toList() + listOf(-33, -1, 32, 63, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val mask = 0x55555555.rotateLeft(shift) xor Int.MIN_VALUE
            val program = extract(shift, mask)
            for (mode in CheckpointMode.entries) {
                val reference = instance(program, observed)
                val fast = instance(program, StoreConfig(checkpointMode = mode))
                for (value in inputs) {
                    val expected = listOf(Value.I32((value ushr (shift and 31)) and mask))
                    assertEquals(expected, reference.invokeI32(value))
                    assertEquals(expected, fast.invokeI32(value))
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                    }
                }
                assertTrue(fast.store.code.registers.usedWords > 0)
            }
        }
        // A full-width mask isolates extraction from the generic pair of two short literals.
        val mask = 0x100ff
        val fast = instance(extract(1, mask))
        val separate = instance(extract(1, mask, operation = 0x72))
        assertEquals(listOf(Value.I32(mask)), fast.invokeI32(-1))
        assertEquals(listOf(Value.I32(Int.MAX_VALUE)), separate.invokeI32(-1))
        val saved = separate.store.code.registers.codeWords - fast.store.code.registers.codeWords
        assertEquals(if (USE_I32_BIT_EXTRACTION) RegisterOp.WIDTH else 0, saved)
        val sites = separate.store.code.registers.siteWords - fast.store.code.registers.siteWords
        assertEquals(if (USE_I32_BIT_EXTRACTION) 2 else 0, sites)
    }

    @Test
    fun extractionUsesTheCurrentRecursiveFrameAndSkipsOnlyTheMask(): Unit = runBlocking {
        val program = module(
            parameters = 1,
            body = listOf(
                LocalGet(0), I32Const(8), Numeric(0x76), I32Const(255), Numeric(0x71),
                LocalGet(0), I32Const(256), Numeric(0x4f),
                If(
                    BlockType.Single(ValType.I32),
                    listOf(LocalGet(0), I32Const(8), Numeric(0x76), Call(0)),
                    listOf(I32Const(0)),
                ),
                Numeric(0x6a),
            ),
        )
        val reference = instance(program, observed)
        val fast = instance(program)
        for (input in listOf(0, 0x12, 0x1234, 0x12345678, Int.MIN_VALUE, -1)) {
            val expected = (input ushr 24) + ((input ushr 16) and 255) + ((input ushr 8) and 255)
            assertEquals(listOf(Value.I32(expected)), fast.invokeI32(input))
            assertEquals(listOf(Value.I32(expected)), reference.invokeI32(input))
            assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
        }
        assertTrue(fast.store.code.registers.usedWords > 0)
    }

    @Test
    fun maskedShiftOfATemporaryPreservesAnEarlierOperandAndTheOriginalStackPeak(): Unit = runBlocking {
        val program = module(
            parameters = 2,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                LocalGet(0), LocalGet(1), I32Const(7), Numeric(0x73),
                I32Const(-3), Numeric(0x76), I32Const(5), Numeric(0x71), Numeric(0x6b),
            ))),
        )
        val fast = instance(program)
        val reference = instance(program, observed)
        assertEquals(reference.invokeI32(19, -1), fast.invokeI32(19, -1))
        assertTrue(fast.store.code.registers.usedWords > 0)
        assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
        val limits = ExecutionLimits(maxValueStackSlots = 2)
        val expected = assertFailsWith<ExecutionTrap> {
            instance(program, observed.copy(limits = limits)).invokeI32(19, -1)
        }
        val trapped = assertFailsWith<ExecutionTrap> {
            instance(program, StoreConfig(limits = limits)).invokeI32(19, -1)
        }
        assertEquals(expected.kind, trapped.kind)
        assertEquals(expected.guestStack, trapped.guestStack)
    }

    @Test
    fun signedShiftsAndDynamicOperandsKeepTheirOwnSemantics(): Unit = runBlocking {
        val bodies = listOf(
            listOf(LocalGet(0), I32Const(8), Numeric(0x75), I32Const(-1), Numeric(0x71)),
            listOf(LocalGet(0), LocalGet(1), Numeric(0x76), I32Const(-1), Numeric(0x71)),
            listOf(LocalGet(0), I32Const(8), Numeric(0x76), LocalGet(1), Numeric(0x71)),
        )
        for (body in bodies) {
            val program = module(parameters = 2, body = listOf(Loop(BlockType.Single(ValType.I32), body)))
            val reference = instance(program, observed)
            val fast = instance(program)
            for (argument in listOf(0, -1, 8, 31, 32, 0x55555555)) {
                assertEquals(reference.invokeI32(-91, argument), fast.invokeI32(-91, argument))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun extractedBitsCanBeStoredWithoutLosingAnIntermediateTee(): Unit = runBlocking {
        fun shifted(tee: Boolean) = module(
            parameters = 1,
            locals = 1,
            body = listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(LocalGet(0), I32Const(8), Numeric(0x76)) +
                    (if (tee) listOf(LocalTee(1)) else emptyList()) +
                    listOf(I32Const(0x7f), Numeric(0x71)) +
                    (if (tee) listOf(LocalGet(1), Numeric(0x6b)) else listOf(LocalSet(1), LocalGet(1))),
            )),
        )
        for (tee in listOf(false, true)) {
            val program = shifted(tee)
            val reference = instance(program, observed)
            val fast = instance(program)
            for (value in listOf(0, -1, 0x12345678, Int.MIN_VALUE)) {
                assertEquals(reference.invokeI32(value), fast.invokeI32(value))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun extractingBitsFromHighLocalSlotsRetainsTheOriginalPlanLimit(): Unit = runBlocking {
        for (locals in 125..126) {
            val program = module(
                parameters = 1,
                locals = locals,
                body = listOf(
                    LocalGet(0), LocalSet(125),
                    Loop(BlockType.Single(ValType.I32), listOf(
                        LocalGet(125), I32Const(35), Numeric(0x76), I32Const(0x55555555), Numeric(0x71),
                    )),
                ),
            )
            val fast = instance(program)
            val reference = instance(program, observed)
            assertEquals(reference.invokeI32(-91), fast.invokeI32(-91))
            assertEquals(locals == 125, fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun twoBinaryOperationsKeepTheirOrderStackPeakAndCheckpointCost(): Unit = runBlocking {
        val opcodes = (0x46..0x4f) + (0x6a..0x6c) + (0x71..0x78)
        val inputs = listOf(Int.MIN_VALUE, -33, -1, 0, 1, 31, 32, Int.MAX_VALUE)
        for (inner in opcodes) for (outer in opcodes) {
            val immediate = inputs[(inner + outer) % inputs.size]
            val body = listOf(LocalGet(0), LocalGet(1), I32Const(immediate), Numeric(inner), Numeric(outer))
            val module = module(
                parameters = 2,
                body = listOf(Loop(BlockType.Single(ValType.I32), body)),
            )
            for (mode in CheckpointMode.entries) {
                val reference = instance(module, observed)
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                for ((j, x) in inputs.withIndex()) {
                    val y = inputs[inputs.lastIndex - j]
                    assertEquals(
                        reference.invokeI32(x, y),
                        fast.invokeI32(x, y),
                        "inner=$inner outer=$outer mode=$mode",
                    )
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                    }
                }
                assertTrue(fast.store.code.registers.usedWords > 0)
            }
        }
    }

    @Test
    fun pairedArithmeticPreservesHighLocalIndicesAndTheSlotLimit(): Unit = runBlocking {
        // Two parameters, 123 locals and a peak of three operands fill the plan.
        val body = listOf(
            LocalGet(0), LocalSet(123), LocalGet(1), LocalSet(124),
            Loop(
                BlockType.Single(ValType.I32),
                listOf(LocalGet(123), LocalGet(124), I32Const(35), Numeric(0x78), Numeric(0x6b)),
            ),
        )
        for (locals in 123..124) {
            val module = module(parameters = 2, locals = locals, body = body)
            val reference = instance(module, observed)
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                assertEquals(reference.invokeI32(-19, 27), fast.invokeI32(-19, 27))
                assertEquals(locals == 123, fast.store.code.registers.usedWords > 0)
            }
        }
    }

    @Test
    fun trailingImmediatesRespectAssociativityAndWrappingArithmetic(): Unit = runBlocking {
        val operations = listOf(0x6a, 0x6b, 0x6c, 0x71, 0x72, 0x73, 0x74, 0x76, 0x78)
        val inputs = listOf(Int.MAX_VALUE to 5, Int.MIN_VALUE to -7, -1 to 31, 0x1234 to 0x4321)
        for (first in operations) for (second in operations) {
            val program = module(
                parameters = 2,
                body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                    LocalGet(0), LocalGet(1), Numeric(first), I32Const(0x40000003), Numeric(second),
                    LocalSet(0), LocalGet(0),
                ))),
            )
            val reference = instance(program, observed)
            val fast = instance(program)
            for ((a, b) in inputs) {
                assertEquals(
                    reference.invokeI32(a, b),
                    fast.invokeI32(a, b),
                    "operations $first and $second on $a and $b",
                )
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun pairedArithmeticDoesNotReadThroughAnInterveningLocalWrite(): Unit = runBlocking {
        val body = listOf(
            LocalGet(0), LocalGet(1), LocalSet(0), LocalGet(0),
            I32Const(3), Numeric(0x6c), Numeric(0x6b), LocalSet(0), LocalGet(0),
        )
        val module = module(parameters = 2, body = listOf(Loop(BlockType.Single(ValType.I32), body)))
        for (interval in listOf(1, 10, 11, 12, 31, 16384)) {
            val reference = instance(module, observed.copy(checkpointInterval = interval))
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            repeat(3) {
                assertEquals(listOf(Value.I32(-5)), fast.invokeI32(7, 4))
                assertEquals(listOf(Value.I32(-5)), reference.invokeI32(7, 4))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
        }
        val limits = ExecutionLimits(maxValueStackSlots = 2)
        val trapped = assertFailsWith<ExecutionTrap> {
            instance(module, observed.copy(limits = limits)).invokeI32(7, 4)
        }
        val actual = assertFailsWith<ExecutionTrap> { instance(module, StoreConfig(limits = limits)).invokeI32(7, 4) }
        assertEquals(trapped.kind, actual.kind)
        assertEquals(trapped.guestStack, actual.guestStack)
    }

    @Test
    fun aPauseAfterPairedArithmeticKeepsTheOriginalLoopSiteAndCountdown() {
        val loop = listOf(
            LocalGet(0), LocalGet(1), I32Const(35), Numeric(0x78), Numeric(0x73), LocalSet(0),
            LocalGet(1), I32Const(1), Numeric(0x6b), LocalSet(1), Br(0),
        )
        val module = module(parameters = 2, body = listOf(Loop(BlockType.Empty, loop), LocalGet(0)))
        val guest = instance(module)
        val store = guest.store
        val root = store.stack.acquireControl(
            ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
        )
        val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 2, 0, root)
        store.stack.frames.addLast(frame)
        store.stack.locals.addLastI32(19)
        store.stack.locals.addLastI32(27)
        val program = checkNotNull(store.code.registers.plan(frame, root))
        val pause = store.requestPause()
        val before = store.meter.remaining
        assertEquals(false, program.execute(store, frame))
        assertEquals(loop.lastIndex, frame.controls.last().pc)
        assertEquals(19 xor 27.rotateRight(3), store.stack.locals.getI32(0))
        assertEquals(26, store.stack.locals.getI32(1))
        assertEquals(0, store.stack.values.size)
        assertEquals(before - (1 + loop.lastIndex), store.meter.remaining)
        pause.resume()
    }

    @Test
    fun nestedExpressionsKeepBranchCostsAndReadBeforeReassignment(): Unit = runBlocking {
        for (write in listOf(emptyList(), listOf(LocalGet(1), LocalSet(0)))) {
            val module = module(
                parameters = 3,
                body = listOf(
                    Block(BlockType.Empty, listOf(LocalGet(1), BrIf(0), I32Const(8), LocalSet(2))),
                    Loop(BlockType.Single(ValType.I32),
                        listOf(LocalGet(0)) + write +
                            listOf(LocalGet(1), LocalGet(2), I32Const(3), Numeric(0x6c), Numeric(0x6a), Numeric(0x6b)),
                    ),
                ),
            )
            for (interval in listOf(1, 8, 15, 16, 33, 16384)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (condition in listOf(0, -3)) {
                    assertEquals(reference.invokeI32(71, condition, 12), fast.invokeI32(71, condition, 12))
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
                assertTrue(fast.store.code.registers.usedWords > 0)
            }
        }
    }
}
