package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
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
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.I32Op
import io.heapy.kwasm.ir.branchTarget
import io.heapy.kwasm.ir.planI32Body
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.verifyStackMaps
import io.heapy.kwasm.ir.visitStackMaps
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class I32ProgramTest {
    private val observed = StoreConfig(listener = object : ExecutionListener {})

    @Test
    fun loopStackMapsKeepTheOuterStackAndRecoverTheTeeCondition() {
        val loop = Loop(BlockType.Empty, listOf(I32Const(0), LocalTee(0), BrIf(0), I32Const(42), set(0)))
        val module = module(locals = 1, body = listOf(Instr.I64Const(7), loop, Instr.Drop(), get(0)))
        val body = (module.functions.single().body[1] as Loop).body
        val plan = checkNotNull(module.planI32Body(0, body, ControlKind.Loop, null, foldExtraction = false))
        plan.verifyStackMaps(module, 0)
        val row = plan.sites.indices.single { plan.savedCondition(it) == 0 }
        // Lose the marker on this detached test plan. Its ordinary stack lacks the branch input.
        plan.code[row * I32Op.WIDTH + 1] = 0
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(module, 0) }
    }

    @Test
    fun aPlanCanBeLoweredFromAnImportedMemoryDeclarationBeforeLinking() {
        val module = ModuleBuilder().apply {
            types += FuncType(emptyList(), listOf(ValType.I32))
            imports += Import("host", "data", ImportDesc.Memory(MemoryType(Limits(1u, null))))
            functions += Function(0, emptyList(), buildList {
                add(I32Const(8))
                add(Instr.Load(0x28, 2, 0u))
                repeat(9) {
                    add(I32Const(it))
                    add(Numeric(0x6A))
                }
            })
        }.build(HEADER).also(ModuleValidator::validate)
        val body = module.functions.single().body as FrozenInstructions
        fun lower(code: ExecutableBody?) = checkNotNull(
            module.planI32Body(0, body, ControlKind.Function, code, foldExtraction = false),
        )
        val cached = lower(ExecutableBody(body))
        val lazy = lower(null)
        assertTrue(cached.usesMemory && !cached.recursive)
        assertContentEquals(cached.code, lazy.code)
        assertEquals(cached.sites.map { it.pc }, lazy.sites.map { it.pc })
        val sites = cached.sites.map { sourcePosition(0, it.scope.body, it.pc) }
        module.visitStackMaps(sites) { index, map ->
            assertEquals(sites[index], map.position)
            assertEquals(cached.sites[index].height, map.operands.size)
        }
    }

    @Test
    fun recursiveProgramsShareOneWorkspaceAndPublishBeforeReentry(): Unit = runBlocking {
        val store = Store()
        val guests = List(96) { Instance(store, recursive(), ResolvedImports()) }
        val scratch = store.code.i32
        assertEquals(0, scratch.scratchWords)
        guests.first().run(2, 5)
        val slots = scratch.slots
        val callers = scratch.callers
        val wordsPerPlan = scratch.usedWords - scratch.scratchWords
        assertTrue(wordsPerPlan > 0 && slots.isNotEmpty() && callers.isNotEmpty())
        fun expected(n: Int, x: Int) = listOf(Value.I32((n + 1) * (2 * x + n) / 2))
        for ((index, guest) in guests.withIndex()) {
            assertEquals(expected(6, index), guest.run(6, index))
        }
        assertEquals(guests.size, scratch.programs)
        assertEquals(wordsPerPlan * guests.size + slots.size + callers.size, scratch.usedWords)
        assertTrue(scratch.usedWords <= MAX_I32_PLAN_WORDS_PER_STORE)
        val stats = store.codeCacheStats()
        assertEquals(wordsPerPlan * guests.size * Int.SIZE_BYTES, stats.i32CodeBytes)
        assertEquals((slots.size + callers.size) * Int.SIZE_BYTES, stats.i32ScratchBytes)
        // The next recursive call after an exit reuses the slots just materialized as guest frames.
        val depth = callers.size + 5
        assertEquals(expected(depth, 7), guests.last().run(depth, 7))
        assertEquals(expected(4, -17), guests.first().run(4, -17))
        assertSame(slots, scratch.slots)
        assertSame(callers, scratch.callers)
        store.cancel()
    }

    @Test
    fun specializationUsesNormalizedOpcodesAndStopsAtTrappingOperators(): Unit = runBlocking {
        fun program(opcode: Int) = module(parameters = 1, body = buildList {
            add(this@I32ProgramTest.get(0))
            repeat(8) {
                add(I32Const(1))
                add(Instr.Numeric(opcode))
            }
        })
        val add = program(0x6A)
        val divide = program(0x6D)
        for (cached in listOf(true, false)) {
            val store = Store()
            try {
                if (!cached) {
                    val bodies = FrozenInstructions.Builder()
                    repeat(MAX_IR_BODIES_PER_STORE) { store.code.planFor(bodies.freeze(listOf(I32Const(it)))) }
                }
                assertEquals(cached, store.code.planFor(add.functions.single().body).ir != null)
                assertEquals(listOf(Value.I32(42)), Instance(store, add, ResolvedImports()).run(34))
                assertEquals(1, store.codeCacheStats().i32Programs)
                assertEquals(listOf(Value.I32(34)), Instance(store, divide, ResolvedImports()).run(34))
                assertEquals(1, store.codeCacheStats().i32Programs)
            } finally {
                store.cancel()
            }
        }
    }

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
                            get(0), get(1), Numeric(opcode), set(2),
                            get(1), I32Const(Int.MIN_VALUE), Numeric(opcode), set(1),
                            I32Const(-2), get(0), Numeric(opcode), get(2), Numeric(0x73),
                            get(1), Numeric(0x73), LocalTee(0), Numeric(0x45),
                            get(0), get(1), Numeric(opcode), get(2), Instr.Select, set(0),
                        ),
                    ),
                    get(0),
                ),
            )
            val ordinary = instance(module, observed)
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                for (i in operands.indices) {
                    val a = operands[i]
                    val b = operands[operands.lastIndex - i]
                    assertEquals(ordinary.run(a, b), fast.run(a, b), "op=$opcode a=$a b=$b mode=$mode")
                }
                assertTrue(fast.store.code.i32.usedWords > 0)
            }
            assertEquals(0, ordinary.store.code.i32.usedWords)
        }
    }

    @Test
    fun pureRightOperandsCanUseTheOriginalLocalWithoutShrinkingTheStackPeak(): Unit = runBlocking {
        fun product(body: List<Instr>) = module(
            parameters = 3,
            body = listOf(Loop(BlockType.Single(ValType.I32), body)),
        )
        val nested = product(listOf(get(0), get(1), get(2), Numeric(0x6a), Numeric(0x6c)))
        val reordered = product(listOf(get(1), get(2), Numeric(0x6a), get(0), Numeric(0x6c)))
        val expected = listOf(Value.I32(35))
        for (mode in CheckpointMode.entries) {
            val left = instance(nested, StoreConfig(checkpointMode = mode))
            val right = instance(reordered, StoreConfig(checkpointMode = mode))
            assertEquals(expected, left.run(5, 3, 4))
            assertEquals(expected, right.run(5, 3, 4))
            // Both plans have the same instruction count. Only the original
            // peak of three operands instead of two needs one extra word.
            val shorter = right.store.code.i32.usedWords
            assertTrue(shorter > 0)
            assertEquals(shorter + 1, left.store.code.i32.usedWords)

            val limits = ExecutionLimits(maxValueStackSlots = 2)
            val reference = instance(nested, observed.copy(limits = limits))
            val restricted = instance(nested, StoreConfig(limits = limits, checkpointMode = mode))
            val trap = assertFailsWith<ExecutionTrap> { reference.run(5, 3, 4) }
            val actual = assertFailsWith<ExecutionTrap> { restricted.run(5, 3, 4) }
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
                            get(0), I32Const(first), compare,
                            get(local), I32Const(second), compare, combine,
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
                        assertEquals(reference.run(input, 0), fast.run(input, 0), "bit $shift, input $input")
                        if (mode == CheckpointMode.Enabled) {
                            assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                        }
                    }
                    assertTrue(fast.store.code.i32.usedWords > 0)
                }
            }

            // Ignoring two differing bits, or assuming the same local, would accept spurious matches.
            for (program in listOf(match(0, 3), match(0, 1, local = 1), match(6, 6))) {
                val fast = instance(program)
                val reference = instance(program, observed)
                for (input in 0..7) {
                    assertEquals(reference.run(input, 1), fast.run(input, 1))
                }
            }
            val merged = instance(match(0, 1))
            val separate = instance(match(0, 3))
            assertEquals(merged.run(0, 0), separate.run(0, 0))
            assertTrue(merged.store.code.i32.usedWords in 1 until separate.store.code.i32.usedWords)
            val limits = ExecutionLimits(maxValueStackSlots = 2)
            val program = match(0, 1)
            val expected = assertFailsWith<ExecutionTrap> {
                instance(program, observed.copy(limits = limits)).run(0, 0)
            }
            val trapped = assertFailsWith<ExecutionTrap> { instance(program, StoreConfig(limits = limits)).run(0, 0) }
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
                        get(1),
                        get(0), I32Const(8), Numeric(0x46),
                        get(0), I32Const(40), Numeric(0x46), Numeric(0x72),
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
                assertEquals(expected, reference.run(input, 40))
                assertEquals(expected, fast.run(input, 40))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
        }
    }

    @Test
    fun unsignedShiftAndConstantMaskKeepTheSourceBitsAndInstructionCost(): Unit = runBlocking {
        fun extract(shift: Int, mask: Int, operation: Int = 0x71) = module(
            parameters = 1,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                get(0), I32Const(shift), Numeric(0x76), I32Const(mask), Numeric(operation),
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
                    assertEquals(expected, reference.run(value))
                    assertEquals(expected, fast.run(value))
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                    }
                }
                assertTrue(fast.store.code.i32.usedWords > 0)
            }
        }
        val fast = instance(extract(1, -1))
        val separate = instance(extract(1, -1, operation = 0x72))
        assertEquals(listOf(Value.I32(Int.MAX_VALUE)), fast.run(-1))
        assertEquals(listOf(Value.I32(-1)), separate.run(-1))
        val saved = separate.store.code.i32.usedWords - fast.store.code.i32.usedWords
        assertEquals(if (USE_I32_BIT_EXTRACTION) I32Op.WIDTH else 0, saved)
    }

    @Test
    fun extractionUsesTheCurrentRecursiveFrameAndSkipsOnlyTheMask(): Unit = runBlocking {
        val program = module(
            parameters = 1,
            body = listOf(
                get(0), I32Const(8), Numeric(0x76), I32Const(255), Numeric(0x71),
                get(0), I32Const(256), Numeric(0x4f),
                If(
                    BlockType.Single(ValType.I32),
                    listOf(get(0), I32Const(8), Numeric(0x76), Call(0)),
                    listOf(I32Const(0)),
                ),
                Numeric(0x6a),
            ),
        )
        val reference = instance(program, observed)
        val fast = instance(program)
        for (input in listOf(0, 0x12, 0x1234, 0x12345678, Int.MIN_VALUE, -1)) {
            val expected = (input ushr 24) + ((input ushr 16) and 255) + ((input ushr 8) and 255)
            assertEquals(listOf(Value.I32(expected)), fast.run(input))
            assertEquals(listOf(Value.I32(expected)), reference.run(input))
            assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
        }
        assertTrue(fast.store.code.i32.usedWords > 0)
    }

    @Test
    fun maskedShiftOfATemporaryPreservesAnEarlierOperandAndTheOriginalStackPeak(): Unit = runBlocking {
        val program = module(
            parameters = 2,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                get(0), get(1), I32Const(7), Numeric(0x73),
                I32Const(-3), Numeric(0x76), I32Const(5), Numeric(0x71), Numeric(0x6b),
            ))),
        )
        val fast = instance(program)
        val reference = instance(program, observed)
        assertEquals(reference.run(19, -1), fast.run(19, -1))
        assertTrue(fast.store.code.i32.usedWords > 0)
        assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
        val limits = ExecutionLimits(maxValueStackSlots = 2)
        val expected = assertFailsWith<ExecutionTrap> { instance(program, observed.copy(limits = limits)).run(19, -1) }
        val trapped = assertFailsWith<ExecutionTrap> { instance(program, StoreConfig(limits = limits)).run(19, -1) }
        assertEquals(expected.kind, trapped.kind)
        assertEquals(expected.guestStack, trapped.guestStack)
    }

    @Test
    fun signedShiftsAndDynamicOperandsKeepTheirOwnSemantics(): Unit = runBlocking {
        val bodies = listOf(
            listOf(get(0), I32Const(8), Numeric(0x75), I32Const(-1), Numeric(0x71)),
            listOf(get(0), get(1), Numeric(0x76), I32Const(-1), Numeric(0x71)),
            listOf(get(0), I32Const(8), Numeric(0x76), get(1), Numeric(0x71)),
        )
        for (body in bodies) {
            val program = module(parameters = 2, body = listOf(Loop(BlockType.Single(ValType.I32), body)))
            val reference = instance(program, observed)
            val fast = instance(program)
            for (argument in listOf(0, -1, 8, 31, 32, 0x55555555)) {
                assertEquals(reference.run(-91, argument), fast.run(-91, argument))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun extractedBitsCanBeStoredWithoutLosingAnIntermediateTee(): Unit = runBlocking {
        fun shifted(tee: Boolean) = module(
            parameters = 1,
            locals = 1,
            body = listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(get(0), I32Const(8), Numeric(0x76)) +
                    (if (tee) listOf(LocalTee(1)) else emptyList()) +
                    listOf(I32Const(0x7f), Numeric(0x71)) +
                    (if (tee) listOf(get(1), Numeric(0x6b)) else listOf(set(1), get(1))),
            )),
        )
        for (tee in listOf(false, true)) {
            val program = shifted(tee)
            val reference = instance(program, observed)
            val fast = instance(program)
            for (value in listOf(0, -1, 0x12345678, Int.MIN_VALUE)) {
                assertEquals(reference.run(value), fast.run(value))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun extractingBitsFromHighLocalSlotsRetainsTheOriginalPlanLimit(): Unit = runBlocking {
        for (locals in 125..126) {
            val program = module(
                parameters = 1,
                locals = locals,
                body = listOf(
                    get(0), set(125),
                    Loop(BlockType.Single(ValType.I32), listOf(
                        get(125), I32Const(35), Numeric(0x76), I32Const(0x55555555), Numeric(0x71),
                    )),
                ),
            )
            val fast = instance(program)
            val reference = instance(program, observed)
            assertEquals(reference.run(-91), fast.run(-91))
            assertEquals(locals == 125, fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun twoBinaryOperationsKeepTheirOrderStackPeakAndCheckpointCost(): Unit = runBlocking {
        val opcodes = (0x46..0x4f) + (0x6a..0x6c) + (0x71..0x78)
        val inputs = listOf(Int.MIN_VALUE, -33, -1, 0, 1, 31, 32, Int.MAX_VALUE)
        for (inner in opcodes) for (outer in opcodes) {
            val immediate = inputs[(inner + outer) % inputs.size]
            val body = listOf(get(0), get(1), I32Const(immediate), Numeric(inner), Numeric(outer))
            val module = module(
                parameters = 2,
                body = listOf(Loop(BlockType.Single(ValType.I32), body)),
            )
            for (mode in CheckpointMode.entries) {
                val reference = instance(module, observed)
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                for ((j, x) in inputs.withIndex()) {
                    val y = inputs[inputs.lastIndex - j]
                    assertEquals(reference.run(x, y), fast.run(x, y), "inner=$inner outer=$outer mode=$mode")
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                    }
                }
                assertTrue(fast.store.code.i32.usedWords > 0)
            }
        }
    }

    @Test
    fun pairedArithmeticPreservesHighLocalIndicesAndTheSlotLimit(): Unit = runBlocking {
        // Two parameters, 123 locals and a peak of three operands fill the plan.
        val body = listOf(
            get(0), set(123), get(1), set(124),
            Loop(
                BlockType.Single(ValType.I32),
                listOf(get(123), get(124), I32Const(35), Numeric(0x78), Numeric(0x6b)),
            ),
        )
        for (locals in 123..124) {
            val module = module(parameters = 2, locals = locals, body = body)
            val reference = instance(module, observed)
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                assertEquals(reference.run(-19, 27), fast.run(-19, 27))
                assertEquals(locals == 123, fast.store.code.i32.usedWords > 0)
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
                    get(0), get(1), Numeric(first), I32Const(0x40000003), Numeric(second),
                    set(0), get(0),
                ))),
            )
            val reference = instance(program, observed)
            val fast = instance(program)
            for ((a, b) in inputs) {
                assertEquals(reference.run(a, b), fast.run(a, b), "operations $first and $second on $a and $b")
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun pairedArithmeticDoesNotReadThroughAnInterveningLocalWrite(): Unit = runBlocking {
        val body = listOf(
            get(0), get(1), set(0), get(0), I32Const(3), Numeric(0x6c), Numeric(0x6b), set(0), get(0),
        )
        val module = module(parameters = 2, body = listOf(Loop(BlockType.Single(ValType.I32), body)))
        for (interval in listOf(1, 10, 11, 12, 31, 16384)) {
            val reference = instance(module, observed.copy(checkpointInterval = interval))
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            repeat(3) {
                assertEquals(listOf(Value.I32(-5)), fast.run(7, 4))
                assertEquals(listOf(Value.I32(-5)), reference.run(7, 4))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
        }
        val limits = ExecutionLimits(maxValueStackSlots = 2)
        val trapped = assertFailsWith<ExecutionTrap> { instance(module, observed.copy(limits = limits)).run(7, 4) }
        val actual = assertFailsWith<ExecutionTrap> { instance(module, StoreConfig(limits = limits)).run(7, 4) }
        assertEquals(trapped.kind, actual.kind)
        assertEquals(trapped.guestStack, actual.guestStack)
    }

    @Test
    fun aPauseAfterPairedArithmeticKeepsTheOriginalLoopSiteAndCountdown() {
        val loop = listOf(
            get(0), get(1), I32Const(35), Numeric(0x78), Numeric(0x73), set(0),
            get(1), I32Const(1), Numeric(0x6b), set(1), Br(0),
        )
        val module = module(parameters = 2, body = listOf(Loop(BlockType.Empty, loop), get(0)))
        val guest = instance(module)
        val store = guest.store
        val root = store.stack.acquireControl(
            ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
        )
        val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 2, 0, root)
        store.stack.frames.addLast(frame)
        store.stack.locals.addLastI32(19)
        store.stack.locals.addLastI32(27)
        val program = checkNotNull(store.code.i32.plan(frame, root))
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
        for (write in listOf(emptyList(), listOf(get(1), set(0)))) {
            val module = module(
                parameters = 3,
                body = listOf(
                    Block(BlockType.Empty, listOf(get(1), BrIf(0), I32Const(8), set(2))),
                    Loop(BlockType.Single(ValType.I32),
                        listOf(get(0)) + write +
                            listOf(get(1), get(2), I32Const(3), Numeric(0x6c), Numeric(0x6a), Numeric(0x6b)),
                    ),
                ),
            )
            for (interval in listOf(1, 8, 15, 16, 33, 16384)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (condition in listOf(0, -3)) {
                    assertEquals(reference.run(71, condition, 12), fast.run(71, condition, 12))
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
                assertTrue(fast.store.code.i32.usedWords > 0)
            }
        }
    }

    @Test
    fun aLongPlanPublishesItsFullRowIndexAndCountdownBeforeAFault() {
        val body = buildList<Instr> {
            repeat(300) {
                add(I32Const(it))
                add(set(0))
            }
            add(LocalGet(0))
            add(Instr.Load(0x28, 0, 65_536u))
        }
        val guest = instance(
            module(locals = 1, pages = 1u, body = body),
            StoreConfig(checkpointInterval = Int.MAX_VALUE),
        )
        val store = guest.store
        try {
            guest.prepareCall(0, tail = false, arguments = emptyList())
            val frame = store.stack.frames.last()
            val control = frame.controls.last()
            val program = checkNotNull(store.code.i32.plan(frame, control))
            assertTrue(program.sites.size > 256)
            store.meter.remaining = 1_500
            assertEquals(false, program.execute(store, frame))
            // Replay both the local read and the load. Only completed pairs consumed time.
            assertEquals(600, control.pc)
            assertEquals(900, store.meter.remaining)
            assertEquals(299, store.stack.locals.getI32(frame.localsBase))
            assertEquals(0, store.stack.values.size)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun aFaultingLoadPublishesTheEarlierOperand(): Unit = runBlocking {
        val module = module(
            parameters = 2,
            pages = 1u,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                get(0), get(1), Instr.Load(0x28, 0, 0u), Numeric(0x6b),
            ))),
        )
        val guest = instance(module)
        val store = guest.store
        val root = store.stack.acquireControl(
            ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
        )
        val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 2, 0, root)
        store.stack.frames.addLast(frame)
        store.stack.locals.addLastI32(73)
        store.stack.locals.addLastI32(-1)
        val program = checkNotNull(store.code.i32.plan(frame, root))
        assertEquals(false, program.execute(store, frame))
        assertEquals(listOf(Value.I32(73)), store.stack.values.toList())
        assertEquals(1, frame.controls.last().pc)
    }

    @Test
    fun aRecursiveBinaryReturnUsesOneRowAndKeepsItsInstructionCost(): Unit = runBlocking {
        val recurse = listOf(get(0), I32Const(1), Numeric(0x6b), Call(0))
        fun recursiveResult(ending: List<Instr>) = module(
            parameters = 1,
            locals = 1,
            body = listOf(
                get(0), Numeric(0x45),
                If(BlockType.Single(ValType.I32), listOf(I32Const(9)), recurse + ending),
            ),
        )
        for (calculation in listOf(
            listOf(I32Const(5), Numeric(0x6a)),
            listOf(get(0), Numeric(0x6b)),
            listOf(set(1), get(0), get(1), Numeric(0x6c)),
            listOf(get(0), I32Const(4), Numeric(0x6a), Numeric(0x73)),
            listOf(set(1), get(0), get(1), I32Const(1), Numeric(0x76), Numeric(0x49)),
        )) {
            val module = recursiveResult(calculation + Instr.Return)
            val implicit = instance(recursiveResult(calculation))
            val explicit = instance(module)
            assertEquals(implicit.run(7), explicit.run(7))
            assertTrue(explicit.store.code.i32.usedWords > 0)
            assertEquals(implicit.store.code.i32.usedWords, explicit.store.code.i32.usedWords)
            for (interval in listOf(1, 13, 37, 127, 16384)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in listOf(0, 1, 7, 151)) {
                    assertEquals(reference.run(n), fast.run(n))
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
            }
            val limits = ExecutionLimits(maxFrames = 5)
            val reference = instance(module, observed.copy(limits = limits))
            val trap = assertFailsWith<ExecutionTrap> { reference.run(6) }
            for (mode in CheckpointMode.entries) {
                val guest = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
                assertEquals(reference.run(4), guest.run(4))
                val actual = assertFailsWith<ExecutionTrap> { guest.run(6) }
                assertEquals(trap.kind, actual.kind)
                assertEquals(trap.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun aBranchReturningAnotherLocalKeepsTheOriginalCheckpointBudget(): Unit = runBlocking {
        for (immediate in listOf(false, true)) {
            val module = module(
                parameters = 3,
                body = listOf(
                    Block(
                        BlockType.Empty,
                        listOf(
                            get(0), if (immediate) I32Const(3) else get(1), Numeric(0x48), BrIf(0),
                            get(0), I32Const(1), Numeric(0x6b), get(1),
                            get(2), I32Const(7), Numeric(0x6a), Call(0), Instr.Return,
                        ),
                    ),
                    get(2),
                ),
            )
            for (interval in listOf(1, 13, 17, 47, 127, 16384)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in listOf(-1, 2, 3, 5, 151)) {
                    val expected = reference.run(n, 4, -7)
                    assertEquals(expected, fast.run(n, 4, -7))
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
                if (interval == 16384) assertTrue(fast.store.code.i32.usedWords > 0)
            }
            val limits = ExecutionLimits(maxFrames = 5)
            val reference = instance(module, observed.copy(limits = limits))
            val trap = assertFailsWith<ExecutionTrap> { reference.run(15, 4, 9) }
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(limits = limits, checkpointMode = mode))
                assertEquals(listOf(Value.I32(9)), fast.run(2, 4, 9))
                val actual = assertFailsWith<ExecutionTrap> { fast.run(15, 4, 9) }
                assertEquals(trap.kind, actual.kind)
                assertEquals(trap.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun callsPreserveLocalsAndParkedOperandsAtEveryCountdownBoundary(): Unit = runBlocking {
        val module = recursive()
        // Sum 5 .. 12, retaining the left operand in each suspended caller.
        val expected = listOf(Value.I32(68))
        for (interval in 1..24) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            assertEquals(expected, fast.run(7, 5), "interval=$interval")
            assertEquals(listOf(Value.I32(42)), fast.run(0, 42))
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
        // The plan uses bounded scratch space. Crossing its limit must still
        // allow a well-formed call deeper than that bounded chain.
        for (mode in CheckpointMode.entries) {
            val fast = instance(module, StoreConfig(checkpointMode = mode))
            assertEquals(listOf(Value.I32(45_150)), fast.run(300, 0))
            assertEquals(listOf(Value.I32(3)), fast.run(1, 1))
        }
    }

    @Test
    fun aBranchToAFusedCallChargesItsArgumentBeforePublishingThePause() {
        for (prefix in listOf(
            listOf(Br(0)),
            listOf(get(0), BrIf(0)),
            listOf(get(0), BrTable(intArrayOf(0), 0)),
        )) {
            val module = module(
                parameters = 1,
                body = listOf(
                    Block(BlockType.Empty, prefix),
                    get(0), I32Const(1), Numeric(0x6b), Call(0),
                ),
            )
            val guest = instance(module)
            val store = guest.store
            val root = store.stack.acquireControl(
                ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
            )
            val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 1, 0, root)
            store.stack.frames.addLast(frame)
            store.stack.locals.addLastI32(7)
            val program = checkNotNull(store.code.i32.plan(frame, root))
            val pause = store.requestPause()
            val before = store.meter.remaining
            assertEquals(false, program.execute(store, frame))
            assertEquals(4, root.pc)
            assertEquals(listOf(Value.I32(6)), store.stack.values.toList())
            assertEquals(before - (1 + prefix.size + 3), store.meter.remaining)
            pause.resume()
        }
    }

    @Test
    fun aFusedArgumentSurvivesRestoringTheLastCallThatDidNotFitInScratch(): Unit = runBlocking {
        val module = module(parameters = 1, body = listOf(
            get(0), If(
                BlockType.Single(ValType.I32),
                listOf(get(0), get(0), I32Const(1), Numeric(0x6b), Call(0), Numeric(0x6a)),
                listOf(I32Const(0)),
            ),
        ))
        val body = module.functions.single().body
        val cost = checkNotNull(module.planI32Body(0, body, ControlKind.Function, null, false)).frameCost
        // Admit the root and one child. The grandchild must start in ordinary VM state.
        val config = StoreConfig(checkpointInterval = 2 * cost + 1)
        val guest = instance(module, config)
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(7)))
        val store = guest.store
        val frame = store.stack.frames.last()
        val program = checkNotNull(store.code.i32.plan(frame, frame.controls.last()))
        assertEquals(false, program.execute(store, frame))

        val state = RuntimeStoreSnapshot(
            guest.captureRuntimeSnapshot(copyMemories = true), store.stack.values.toList(),
            store.stack.snapshotFrames(guest), null, store.fuel, store.meter.remaining,
        )
        assertEquals(listOf(5, 4), state.frames.map { it.controls.last().pc })
        assertEquals(listOf(Value.I32(7), Value.I32(6), Value.I32(5)), state.valueStack())
        val restored = instance(module, config)
        restored.store.restoreSnapshotState(restored, state)
        val reference = instance(module, observed.copy(checkpointInterval = config.checkpointInterval))
        assertEquals(reference.run(7), restored.resume())
        assertEquals(reference.store.meter.remaining, restored.store.meter.remaining)
    }

    @Test
    fun countdownSurvivesRecursiveArgumentsReturnsAndEarlyExits(): Unit = runBlocking {
        for (rhs in listOf(I32Const(1), get(1))) {
            val module = module(
                parameters = 1, locals = 1,
                body = listOf(
                    I32Const(1), set(1),
                    get(0), I32Const(0), Numeric(0x4a),
                    If(
                        BlockType.Single(ValType.I32),
                        listOf(get(0), get(0), rhs, Numeric(0x6b), Call(0), Numeric(0x6a)),
                        listOf(I32Const(0)),
                    ),
                ),
            )
            for (interval in (1..48) + listOf(127, 128, 255, 512, 16_384, Int.MAX_VALUE)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in listOf(0, 1, 2, 14, 35)) {
                    assertEquals(reference.run(n), fast.run(n))
                    assertEquals(
                        reference.store.meter.remaining, fast.store.meter.remaining,
                        "countdown after $n levels with interval $interval",
                    )
                }
            }
            val limits = ExecutionLimits(maxFrames = 5)
            val reference = instance(module, observed.copy(limits = limits))
            val expected = assertFailsWith<ExecutionTrap> { reference.run(6) }
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
                val trap = assertFailsWith<ExecutionTrap> { fast.run(6) }
                assertEquals(expected.kind, trap.kind)
                assertEquals(expected.guestStack, trap.guestStack)
                if (mode == CheckpointMode.Enabled) {
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
                assertTrue(fast.store.code.i32.usedWords > 0)
            }
        }
    }

    @Test
    fun lowFrameAndValueLimitsKeepTheOriginalTrapAndGuestStack(): Unit = runBlocking {
        val module = recursive()
        for (limits in listOf(
            ExecutionLimits(maxFrames = 7),
            ExecutionLimits(maxValueStackSlots = 1),
            ExecutionLimits(maxValueStackSlots = 11),
        )) {
            val config = StoreConfig(limits = limits)
            val reference = instance(module, observed.copy(limits = limits))
            val expected = assertFailsWith<ExecutionTrap> { reference.run(21, 0) }
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, config.copy(checkpointMode = mode))
                val actual = assertFailsWith<ExecutionTrap> { fast.run(21, 0) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun typedIfResumesInsideRecursiveCallersOnFault(): Unit = runBlocking {
        val module = recursive(trap = true)
        val ordinary = instance(module, observed)
        val expected = assertFailsWith<ExecutionTrap> { ordinary.run(4, -5) }
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, expected.kind)
        assertEquals(5, expected.guestStack.size)
        val fast = instance(module)
        val trap = assertFailsWith<ExecutionTrap> { fast.run(4, -5) }
        assertEquals(expected.guestStack, trap.guestStack)
        assertEquals(expected.message, trap.message)
        assertTrue(fast.store.code.i32.usedWords > 0)
        assertEquals(listOf(Value.I32(0)), fast.run(0, 0))
    }

    @Test
    fun aTableCanJumpBackToTheLoopOrForwardToItsExit(): Unit = runBlocking {
        val loop = Loop(BlockType.Empty, listOf(
            get(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrTable(intArrayOf(1), 0),
        ))
        val module = module(parameters = 1, body = listOf(Block(BlockType.Empty, listOf(loop)), get(0)))
        val guest = instance(module)
        val reference = instance(module, observed)
        val store = guest.store
        try {
            for (input in listOf(1, 2, 17)) {
                assertEquals(reference.run(input), guest.run(input))
                assertEquals(reference.store.meter.remaining, store.meter.remaining)
            }
            guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(4)))
            val frame = store.stack.frames.last()
            val plan = checkNotNull(store.code.i32.plan(frame, frame.controls.last()))
            val before = store.meter.remaining
            val pause = store.requestPause()
            try {
                assertEquals(false, plan.execute(store, frame))
                assertEquals(4, frame.controls.last().pc)
                assertEquals(listOf(Value.I32(3)), store.stack.values.toList())
                assertEquals(3, store.stack.locals.getI32(frame.localsBase))
                assertEquals(before - 6, store.meter.remaining)
            } finally {
                pause.resume()
            }
        } finally {
            store.cancel()
            reference.store.cancel()
        }
    }

    @Test
    fun tableTargetsAndNestedBranchesHandleUnsignedDefaultAndBothLoopEdges(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            locals = 1,
            body = listOf(
                Block(
                    BlockType.Empty,
                    listOf(
                        Block(
                            BlockType.Empty,
                            listOf(
                                Block(BlockType.Empty, listOf(get(0), BrTable(intArrayOf(0, 1), 2))),
                                I32Const(8), set(1), Br(1),
                            ),
                        ),
                        I32Const(23), set(1),
                    ),
                ),
                Loop(
                    BlockType.Empty,
                    listOf(
                        get(1), I32Const(1), Numeric(0x6a), set(1),
                        get(1), I32Const(3), Numeric(0x48), BrIf(0),
                    ),
                ),
                get(1),
            ),
        )
        for (interval in listOf(1, 3, 5, 6, 8, 24, 16_384)) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            val reference = instance(module, observed.copy(checkpointInterval = interval))
            for ((input, expected) in listOf(0 to 9, 1 to 24, 2 to 3, -1 to 3, Int.MIN_VALUE to 3)) {
                assertEquals(listOf(Value.I32(expected)), fast.run(input))
                assertEquals(listOf(Value.I32(expected)), reference.run(input))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun aReadOnlyFunctionSeesHostWritesAndGrowthAndKeepsTheOriginalTrap(): Unit = runBlocking {
        for ((load, width) in listOf(0x28 to 4, 0x2c to 1, 0x2d to 1, 0x2e to 2, 0x2f to 2)) {
            val module = module(
                parameters = 1,
                pages = 1u,
                body = listOf(
                    Loop(
                        BlockType.Single(ValType.I32),
                        listOf(I32Const(11), get(0), Instr.Load(load, 0, 3u), Numeric(0x6a)),
                    ),
                ),
            )
            for (mode in CheckpointMode.entries) {
                val reference = instance(module, observed)
                val guest = instance(module, StoreConfig(checkpointMode = mode))
                val last = 65_536 - width - 3
                for (value in listOf(0, 0x81, 0x92)) {
                    for (vm in listOf(reference, guest)) {
                        vm.memories.single().store((last + 3).toLong(), ByteArray(width) { value.toByte() })
                    }
                    assertEquals(reference.run(last), guest.run(last))
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
                    }
                }
                assertTrue(guest.store.code.i32.usedWords > 0)
                for (address in listOf(last + 1, -1)) {
                    val expected = assertFailsWith<ExecutionTrap> { reference.run(address) }
                    val actual = assertFailsWith<ExecutionTrap> { guest.run(address) }
                    assertEquals(expected.kind, actual.kind)
                    assertEquals(expected.guestStack, actual.guestStack)
                    assertEquals(expected.message, actual.message)
                }
                for (vm in listOf(reference, guest)) {
                    val memory = vm.memories.single()
                    assertEquals(1, memory.grow(1))
                    memory.store(65_539L, ByteArray(width) { 0x7f })
                }
                assertEquals(reference.run(65_536), guest.run(65_536))
            }
        }
    }

    @Test
    fun arithmeticBetweenALoadAndAStoreKeepsBothTrapSitesAndTheStackPeak(): Unit = runBlocking {
        val module = module(
            parameters = 2,
            pages = 1u,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                get(0), get(1), get(0), Instr.Load(0x2d, 0, 0u),
                I32Const(5), Numeric(0x77), Numeric(0x73),
                Instr.Store(0x36, 0, 1u),
                get(0), Instr.Load(0x28, 0, 1u),
            ))),
        )
        val body = module.functions.single().body
        val plan = checkNotNull(module.planI32Body(0, body, ControlKind.Function, null, false))
        assertTrue(plan.sites.indices.any { index ->
            val row = index * I32Op.WIDTH
            plan.code[row] and 255 == 0x73 && plan.code[row + 2] ushr 16 == 0x77
        })
        for (mode in CheckpointMode.entries) {
            val ordinary = instance(module, observed)
            val fast = instance(module, StoreConfig(checkpointMode = mode))
            for (guest in listOf(ordinary, fast)) guest.memories.single().storeByte(11, 0xb5)
            assertEquals(ordinary.run(11, -42), fast.run(11, -42))
            assertTrue(fast.store.code.i32.usedWords > 0)
            for (address in listOf(65_533, 65_535, -1)) {
                val expected = assertFailsWith<ExecutionTrap> { ordinary.run(address, 43) }
                val actual = assertFailsWith<ExecutionTrap> { fast.run(address, 43) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                if (mode == CheckpointMode.Enabled) {
                    assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                }
            }
            assertContentEquals(ordinary.memories.single().borrowBytes(), fast.memories.single().borrowBytes())
        }
        val limits = ExecutionLimits(maxValueStackSlots = 3)
        val ordinary = instance(module, observed.copy(limits = limits))
        val fast = instance(module, StoreConfig(limits = limits))
        val expected = assertFailsWith<ExecutionTrap> { ordinary.run(11, -42) }
        val actual = assertFailsWith<ExecutionTrap> { fast.run(11, -42) }
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.guestStack, actual.guestStack)
    }

    @Test
    fun unalignedMemoryAccessUsesTheCurrentMemoryAndChecksTheFullRange(): Unit = runBlocking {
        for ((load, store, width) in listOf(
            Triple(0x28, 0x36, 4), Triple(0x2c, 0x3a, 1), Triple(0x2d, 0x3a, 1),
            Triple(0x2e, 0x3b, 2), Triple(0x2f, 0x3b, 2),
        )) {
            val module = module(
                parameters = 2,
                pages = 1u,
                body = listOf(
                    Loop(
                        BlockType.Single(ValType.I32),
                        listOf(
                            get(0), get(1), Instr.Store(store, 0, 3u),
                            get(0), Instr.Load(load, 0, 3u),
                        ),
                    ),
                ),
            )
            val ordinary = instance(module, observed)
            val fast = instance(module)
            val value = 0x89ab_cdefu.toInt()
            for (address in listOf(0, 2, 65_536 - width - 3)) {
                assertEquals(ordinary.run(address, value), fast.run(address, value))
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
            for (address in listOf(65_536 - width - 2, -1, Int.MAX_VALUE)) {
                val expected = assertFailsWith<ExecutionTrap> { ordinary.run(address, 42) }
                val actual = assertFailsWith<ExecutionTrap> { fast.run(address, 42) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                assertEquals(expected.message, actual.message)
            }
            assertContentEquals(ordinary.memories.single().borrowBytes(), fast.memories.single().borrowBytes())
            for (guest in listOf(ordinary, fast)) assertEquals(1, guest.memories.single().grow(1))
            assertEquals(ordinary.run(65_536, value), fast.run(65_536, value))
            assertContentEquals(ordinary.memories.single().borrowBytes(), fast.memories.single().borrowBytes())
        }
    }

    @Test
    fun specializedAccessCannotSeeSparePagesAndRefreshesTheLimitAfterGrowth(): Unit = runBlocking {
        val guest = instance(ModuleBuilder().apply {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            memories += Memory(MemoryType(Limits(4u, 8u)))
            functions += Function(0, emptyList(), listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(get(0), I32Const(43), Instr.Store(0x36, 0, 0u), get(0), Instr.Load(0x28, 0, 0u)),
            )))
            exports += Export("run", ExportDesc.Function(0))
        }.build(HEADER).also(ModuleValidator::validate))
        val memory = guest.memories.single()
        assertEquals(4, memory.grow(1))
        val end = memory.byteSize
        assertEquals(6, memory.capacityPages)
        assertEquals(listOf(Value.I32(43)), guest.run(end - 4))
        assertTrue(guest.store.code.i32.usedWords > 0)
        val trap = assertFailsWith<ExecutionTrap> { guest.run(end) }
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
        assertEquals(6, memory.capacityPages)
        assertEquals(5, memory.grow(1))
        assertEquals(listOf(Value.I32(43)), guest.run(end))
        guest.store.cancel()
    }

    @Test
    fun emptyMemoryAndLargeOffsetNeverWrapIntoAnArrayAccess(): Unit = runBlocking {
        val module = module(
            pages = 0u,
            body = listOf(
                Loop(BlockType.Single(ValType.I32), listOf(I32Const(0), Instr.Load(0x28, 0, Int.MAX_VALUE.toUInt()))),
            ),
        )
        val fast = instance(module)
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, assertFailsWith<ExecutionTrap> { fast.run() }.kind)
        assertTrue(fast.store.code.i32.usedWords > 0)
    }

    @Test
    fun storesBeforeASlowExitAreNotReplayed(): Unit = runBlocking {
        val module = module(
            pages = 1u,
            body = listOf(
                Loop(
                    BlockType.Single(ValType.I32),
                    listOf(
                        I32Const(0), I32Const(0), Instr.Load(0x28, 0, 0u),
                        I32Const(1), Numeric(0x6a), Instr.Store(0x36, 0, 0u),
                        I32Const(-1), Instr.Load(0x28, 0, 0u),
                    ),
                ),
            ),
        )
        for (interval in 1..12) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            repeat(2) { i ->
                assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, assertFailsWith<ExecutionTrap> { fast.run() }.kind)
                assertEquals(i + 1, fast.memories.single().loadByte(0))
            }
        }
    }

    @Test
    fun fuelAndUnsupportedInstructionsKeepOrdinarySemantics(): Unit = runBlocking {
        val metered = instance(recursive(), StoreConfig(fuelEnabled = true, initialFuel = 3))
        assertEquals(TrapKind.OUT_OF_FUEL, assertFailsWith<OutOfFuel> { metered.run(3, 0) }.kind)
        assertEquals(0, metered.store.code.i32.usedWords)
        val division = instance(
            module(
                parameters = 1,
                body = listOf(Loop(BlockType.Single(ValType.I32), listOf(I32Const(10), get(0), Numeric(0x6d)))),
            ),
        )
        assertEquals(listOf(Value.I32(5)), division.run(2))
        assertEquals(TrapKind.INTEGER_DIVIDE_BY_ZERO, assertFailsWith<ExecutionTrap> { division.run(0) }.kind)
        assertEquals(0, division.store.code.i32.usedWords)
    }

    @Test
    fun aRunningLoopPublishesItsCallersForPauseSnapshotAndRestore(): Unit = runBlocking {
        withTimeout(10_000) {
            val module = module(
                parameters = 1,
                locals = 1,
                pages = 1u,
                body = listOf(
                    get(0),
                    If(
                        BlockType.Single(ValType.I32),
                        listOf(get(0), get(0), I32Const(1), Numeric(0x6b), Call(0), Numeric(0x6a)),
                        listOf(
                            Loop(
                                BlockType.Empty,
                                listOf(
                                    get(1), I32Const(1), Numeric(0x6a), set(1),
                                    I32Const(0), Instr.Load(0x2d, 0, 0u), Numeric(0x45), BrIf(0),
                                ),
                            ),
                            get(1),
                        ),
                    ),
                ),
            )
            val fast = instance(module)
            val store = fast.store
            val invocation = async(Dispatchers.Default) { fast.run(4) }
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
            assertTrue(store.code.i32.usedWords > 0)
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
            withTimeout(100) { fast.run() }
        }
        assertTrue(fast.store.code.i32.usedWords > 0)
        assertTrue(fast.store.poisoned)
        assertFailsWith<PoisonedStoreException> { fast.run() }
    }

    @Test
    fun aNestedFunctionKeepsItsCallersStackAndCountsTheExistingFrames(): Unit = runBlocking {
        val module = ModuleBuilder().apply {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(I32Const(100), get(0), Call(1), Numeric(0x6a)))
            functions += Function(
                0, emptyList(),
                listOf(
                    Block(
                        BlockType.Empty,
                        listOf(
                            get(0), I32Const(1), Numeric(0x48), BrIf(0),
                            I32Const(1), get(0), I32Const(1), Numeric(0x6b), Call(1), Numeric(0x6a), Instr.Return,
                        ),
                    ),
                    get(0),
                ),
            )
            exports += Export("run", ExportDesc.Function(0))
        }.build(HEADER).also(ModuleValidator::validate)
        val fast = instance(module)
        assertEquals(listOf(Value.I32(117)), fast.run(17))
        assertTrue(fast.store.code.i32.usedWords > 0)
        for (limit in listOf(ExecutionLimits(maxFrames = 5), ExecutionLimits(maxValueStackSlots = 7))) {
            val ordinary = instance(module, observed.copy(limits = limit))
            val restricted = instance(module, StoreConfig(limits = limit))
            val expected = assertFailsWith<ExecutionTrap> { ordinary.run(17) }
            val actual = assertFailsWith<ExecutionTrap> { restricted.run(17) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
        }
    }

    @Test
    fun overwritingALocalPreservesTheOldOperandAtTheSlotLimit(): Unit = runBlocking {
        // One argument and two operand slots leave room for exactly 125 locals.
        for (locals in 125..126) {
            val module = module(
                parameters = 1,
                locals = locals,
                body = listOf(
                    Loop(BlockType.Single(ValType.I32), listOf(get(0), I32Const(99), set(0), get(0), Numeric(0x6b))),
                ),
            )
            val reference = instance(module, observed)
            for (mode in CheckpointMode.entries) {
                val candidate = instance(module, StoreConfig(checkpointMode = mode))
                for (n in listOf(Int.MIN_VALUE, -1, 0, 100, Int.MAX_VALUE)) {
                    assertEquals(listOf(Value.I32(n - 99)), reference.run(n))
                    assertEquals(reference.run(n), candidate.run(n))
                }
                assertEquals(locals == 125, candidate.store.code.i32.usedWords > 0)
            }
        }
    }

    @Test
    fun anUntakenArmCannotExhaustTheValueStack(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            body = listOf(
                get(0),
                If(
                    BlockType.Single(ValType.I32),
                    listOf(I32Const(42)),
                    listOf(I32Const(15), I32Const(27), Numeric(0x6a)),
                ),
            ),
        )
        val limits = ExecutionLimits(maxValueStackSlots = 1)
        val reference = instance(module, observed.copy(limits = limits))
        val expected = assertFailsWith<ExecutionTrap> { reference.run(0) }
        for (mode in CheckpointMode.entries) {
            val candidate = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
            assertEquals(listOf(Value.I32(42)), candidate.run(1))
            val trap = assertFailsWith<ExecutionTrap> { candidate.run(0) }
            assertEquals(expected.kind, trap.kind)
            assertEquals(expected.guestStack, trap.guestStack)
            assertEquals(listOf(Value.I32(42)), candidate.run(-1))
        }
    }

    @Test
    fun recursiveParametersShareOneLocalBudgetAcrossPlannedAndOrdinaryFrames(): Unit = runBlocking {
        val module = recursive()
        for (limit in listOf(6, 7)) {
            val limits = ExecutionLimits(maxLocalStackSlots = limit)
            val reference = instance(module, observed.copy(limits = limits))
            val expected = assertFailsWith<ExecutionTrap> { reference.run(3, 1) }
            assertEquals(TrapKind.CALL_STACK_EXHAUSTED, expected.kind)
            assertEquals(3, expected.guestStack.size)
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
                val actual = assertFailsWith<ExecutionTrap> { fast.run(3, 1) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                assertTrue(fast.store.code.i32.usedWords > 0)
                assertEquals(0, fast.store.stack.locals.size)
                assertEquals(listOf(Value.I32(6)), fast.run(2, 1))
            }
        }
    }

    @Test
    fun localBudgetIncludesDeclaredLocalsAndReleasesTailCalls(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { ExecutionLimits(maxLocalStackSlots = -1) }
        fun guest(limit: Int, call: Instr): Instance = instance(
            module(
                parameters = 1, locals = 2,
                body = listOf(
                    get(0),
                    If(
                        BlockType.Single(ValType.I32),
                        listOf(get(0), I32Const(1), Numeric(0x6b), call),
                        listOf(get(2)),
                    ),
                ),
            ),
            StoreConfig(limits = ExecutionLimits(maxLocalStackSlots = limit)),
        )
        val tooSmall = guest(2, Call(0))
        assertEquals(TrapKind.CALL_STACK_EXHAUSTED, assertFailsWith<ExecutionTrap> { tooSmall.run(0) }.kind)
        assertEquals(0, tooSmall.store.stack.locals.size)
        val ordinary = guest(5, Call(0))
        assertEquals(TrapKind.CALL_STACK_EXHAUSTED, assertFailsWith<ExecutionTrap> { ordinary.run(1) }.kind)
        assertEquals(listOf(Value.I32(0)), guest(6, Call(0)).run(1))
        assertEquals(listOf(Value.I32(0)), guest(3, Instr.Call(0, tail = true)).run(500))
        val none = instance(
            module(body = listOf(I32Const(42))),
            StoreConfig(limits = ExecutionLimits(maxLocalStackSlots = 0)),
        )
        assertEquals(listOf(Value.I32(42)), none.run())
    }

    @Test
    fun ineligiblePrefixesDoNotStarveLaterCodeOrRepeatPlanning(): Unit = runBlocking {
        val program = ModuleBuilder().apply {
            types += FuncType(emptyList(), listOf(ValType.I32))
            repeat(512) { functions += Function(0, emptyList(), listOf(I32Const(it))) }
            functions += Function(0, emptyList(), buildList {
                add(I32Const(34))
                repeat(8) {
                    add(I32Const(1))
                    add(Numeric(0x6a))
                }
            })
        }.build(HEADER).also(ModuleValidator::validate)
        val guest = Instance(program)
        repeat(2) {
            repeat(512) { index -> assertEquals(listOf(Value.I32(index)), guest.invokeFunction(index)) }
            assertEquals(listOf(Value.I32(42)), guest.invokeFunction(512))
            val stats = guest.store.codeCacheStats()
            assertEquals(513, stats.plannedBodies)
            assertEquals(513, stats.i32Candidates)
            assertEquals(1, stats.i32Programs)
            assertTrue(stats.i32CodeBytes + stats.i32ScratchBytes in 1..MAX_I32_PLAN_WORDS_PER_STORE * Int.SIZE_BYTES)
        }
    }

    @Test
    fun oneStoreSharesCodeAcrossInstancesButReadsEachInstancesMemory(): Unit = runBlocking {
        val program = module(
            parameters = 1, pages = 1u,
            body = listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(I32Const(11), get(0), Instr.Load(0x2d, 0, 3u), Numeric(0x6a)),
            )),
        )
        val store = Store()
        val first = Instance(store, program, ResolvedImports())
        val second = Instance(store, program, ResolvedImports())
        first.memories.single().storeByte(3, 5)
        second.memories.single().storeByte(3, 31)
        repeat(3) {
            assertEquals(listOf(Value.I32(16)), first.run(0))
            assertEquals(listOf(Value.I32(42)), second.run(0))
            assertEquals(1, store.codeCacheStats().i32Programs)
        }
    }

    @Test
    fun plansAreBoundedAndNeverAliasDifferentInstancesInOneStore(): Unit = runBlocking {
        val store = Store()
        val guests = List(132) { n ->
            val module = module(
                parameters = 1,
                body = listOf(Loop(BlockType.Single(ValType.I32), listOf(get(0), I32Const(n), Numeric(0x6a)))),
            )
            Instance(store, module, ResolvedImports())
        }
        repeat(2) { pass ->
            for ((n, guest) in guests.withIndex()) assertEquals(listOf(Value.I32(n + pass)), guest.run(pass))
        }
        val used = store.code.i32.usedWords
        assertTrue(used in 1..MAX_I32_PLAN_WORDS_PER_STORE)
        for (n in guests.indices.reversed()) assertEquals(listOf(Value.I32(n)), guests[n].run(0))
        assertEquals(used, store.code.i32.usedWords)
    }

    @Test
    fun aNegativeEntryCannotHideAnotherInstanceAtTheSameIndex(): Unit = runBlocking {
        val store = Store()
        fun guest(increment: Int, eligible: Boolean): Instance {
            val body = mutableListOf<Instr>(get(0))
            repeat(if (eligible) 8 else 1) {
                body += I32Const(increment)
                body += Numeric(0x6a)
            }
            return Instance(store, module(parameters = 1, body = body), ResolvedImports())
        }
        val first = guest(1, eligible = true)
        val short = guest(2, eligible = false)
        val last = guest(3, eligible = true)
        assertEquals(listOf(Value.I32(10)), first.run(2))
        val words = store.code.i32.usedWords
        assertTrue(words > 0)
        assertEquals(listOf(Value.I32(4)), short.run(2))
        assertEquals(words, store.code.i32.usedWords)
        repeat(3) {
            assertEquals(listOf(Value.I32(26)), last.run(2))
            assertEquals(listOf(Value.I32(4)), short.run(2))
            assertEquals(listOf(Value.I32(10)), first.run(2))
            assertEquals(2 * words - store.code.i32.scratchWords, store.code.i32.usedWords)
        }
    }

    @Test
    fun equalLengthLoopsInTheSameFunctionKeepSeparatePlansAfterSaturation(): Unit = runBlocking {
        val body = buildList {
            // Keep the entire function on the ordinary path, with individual eligible loops.
            add(Instr.I64Const(0))
            add(Instr.Drop())
            for (step in 1..160) {
                val loop = listOf(
                    this@I32ProgramTest.get(0), I32Const(step), Numeric(0x6a), set(0),
                    I32Const(0), BrIf(0),
                )
                add(Loop(BlockType.Empty, loop))
            }
            add(this@I32ProgramTest.get(0))
        }
        val module = module(parameters = 1, body = body)
        val ordinary = instance(module, observed)
        val fast = instance(module)
        for (value in listOf(0, -1, Int.MAX_VALUE)) {
            assertEquals(ordinary.run(value), fast.run(value))
        }
        assertTrue(fast.store.code.i32.usedWords in 1..MAX_I32_PLAN_WORDS_PER_STORE)
    }

    @Test
    fun isolatedLoopsKeepTheOuterStackAndWriteLocalsBackOnFallthrough(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            locals = 1,
            body = listOf(
                // This i64 value belongs to the enclosing function. The loop
                // can only use its own operands and the shared i32 locals.
                Instr.I64Const(123),
                Loop(
                    BlockType.Empty,
                    listOf(
                        get(1), I32Const(1), Numeric(0x6a), set(1),
                        get(1), get(0), Numeric(0x48), BrIf(0),
                    ),
                ),
                Instr.Drop(),
                // A second body at the same function index must have its own plan.
                Loop(
                    BlockType.Empty,
                    listOf(
                        get(1), I32Const(5), Numeric(0x6a), set(1),
                        get(1), I32Const(19), Numeric(0x48), BrIf(0),
                    ),
                ),
                get(1),
            ),
        )
        for (interval in listOf(1, 5, 7, 9, 10, 11, 12, 13, 14, 16_384)) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            for (bound in listOf(3, 5, 42)) {
                assertEquals(instance(module, observed).run(bound), fast.run(bound))
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun nestedLoopFaultRestoresItsControlAboveAnUnrelatedOperand(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            pages = 1u,
            body = listOf(
                Instr.I64Const(123),
                Loop(
                    BlockType.Empty,
                    listOf(
                        I32Const(0), I32Const(42), Instr.Store(0x36, 0, 0u),
                        get(0), If(
                            BlockType.Empty,
                            listOf(I32Const(-1), Instr.Load(0x28, 0, 0u), set(0)),
                            emptyList(),
                        ),
                    ),
                ),
                Instr.Drop(), get(0),
            ),
        )
        val fast = instance(module)
        val ordinary = instance(module, observed)
        val expected = assertFailsWith<ExecutionTrap> { ordinary.run(1) }
        val actual = assertFailsWith<ExecutionTrap> { fast.run(1) }
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.guestStack, actual.guestStack)
        assertEquals(42, fast.memories.single().loadByte(0))
        assertTrue(fast.store.code.i32.usedWords > 0)
        assertEquals(listOf(Value.I32(0)), fast.run(0))
    }

    @Test
    fun ifConditionsPreserveBothArmsAndTheInitialOperandPeak(): Unit = runBlocking {
        fun select(condition: List<Instr>) = module(
            parameters = 2,
            body = listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(I32Const(8)) + condition + listOf(
                    If(BlockType.Single(ValType.I32), listOf(I32Const(13)), listOf(I32Const(23))),
                    Numeric(0x6a),
                ),
            )),
        )
        val operands = listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
        for (opcode in 0x46..0x4f) {
            for (right in listOf(get(1), I32Const(-1))) {
                val module = select(listOf(get(0), right, Numeric(opcode)))
                for (interval in listOf(1, 10, 11, 12, 16_384)) {
                    val fast = instance(module, StoreConfig(checkpointInterval = interval))
                    val ordinary = instance(module, observed.copy(checkpointInterval = interval))
                    for (a in operands) for (b in operands) {
                        assertEquals(ordinary.run(a, b), fast.run(a, b))
                        assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                    }
                    // Eight rows, two locals, three operands and a return address.
                    if (interval == 16_384) assertEquals(8 * I32Op.WIDTH + 5, fast.store.code.i32.usedWords)
                }
                val limit = StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 2))
                val trap = assertFailsWith<ExecutionTrap> { instance(module, limit).run(3, 5) }
                assertEquals(TrapKind.STACK_EXHAUSTED, trap.kind)
            }
        }
        for (condition in listOf(
            listOf(get(0)),
            listOf(get(0), Numeric(0x45)),
            listOf(get(0), get(1), Numeric(0x73), Numeric(0x45)),
            // The value from the then arm must not bypass the next if.
            listOf(get(1), If(BlockType.Single(ValType.I32), listOf(get(0)), listOf(get(1)))),
        )) {
            val module = select(condition)
            val fast = instance(module)
            val ordinary = instance(module, observed)
            for (a in operands) for (b in operands) {
                assertEquals(ordinary.run(a, b), fast.run(a, b))
                assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun aLocalBranchUsesTheSlotForEitherPolarity(): Unit = runBlocking {
        fun countdown(suffix: List<Instr>) = module(
            parameters = 1,
            body = listOf(
                Loop(BlockType.Empty, listOf(get(0), I32Const(1), Numeric(0x6b)) + suffix),
                get(0),
            ),
        )
        val tee = instance(countdown(listOf(LocalTee(0), BrIf(0))))
        val direct = countdown(listOf(set(0), get(0), BrIf(0)))
        val inverted = countdown(listOf(set(0), get(0), Numeric(0x45), BrIf(0)))
        assertEquals(listOf(Value.I32(0)), tee.run(7))
        assertTrue(tee.store.code.i32.usedWords > 0)
        for ((module, inputs) in listOf(direct to listOf(1, 7, 400), inverted to listOf(1, 7, -1))) {
            for (interval in listOf(1, 7, 12, 31, 16384)) {
                val ordinary = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in inputs) {
                    assertEquals(ordinary.run(n), fast.run(n))
                    assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                }
                if (interval == 16384) assertEquals(tee.store.code.i32.usedWords, fast.store.code.i32.usedWords)
            }
        }
    }

    @Test
    fun localBranchSlowExitsRestartBeforeReadingTheCondition(): Unit = runBlocking {
        for (input in listOf(0, 7)) {
            val condition = if (input == 0) listOf(get(0), Numeric(0x45)) else listOf(get(0))
            val module = module(
                parameters = 1,
                body = listOf(I32Const(42), Loop(BlockType.Empty, condition + BrIf(0))),
            )
            val restricted = instance(module, StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 1)))
            val fallthrough = if (input == 0) 7 else 0
            assertEquals(TrapKind.STACK_EXHAUSTED, assertFailsWith<ExecutionTrap> { restricted.run(fallthrough) }.kind)

            val guest = instance(module)
            val store = guest.store
            val root = store.stack.acquireControl(
                ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
            )
            val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 1, 0, root)
            store.stack.frames.addLast(frame)
            store.stack.locals.addLastI32(input)
            val program = checkNotNull(store.code.i32.plan(frame, root))
            val pause = store.requestPause()
            val before = store.meter.remaining
            assertEquals(false, program.execute(store, frame))
            assertEquals(ControlKind.Loop, frame.controls.last().kind)
            assertEquals(0, frame.controls.last().pc)
            assertEquals(listOf(Value.I32(42)), store.stack.values.toList())
            assertEquals(before - 2, store.meter.remaining)
            pause.resume()
        }
    }

    @Test
    fun aSlowTeeBranchRestoresItsConditionAboveEarlierOperands() {
        val producers = listOf(
            listOf(I32Const(-2)) to -2,
            listOf(get(0)) to 12,
            listOf(get(0), I32Const(1), Numeric(0x6b)) to 11,
            listOf(get(0), Instr.Load(0x2d, 0, 0u)) to 91,
            listOf(I32Const(12), Instr.Load(0x2d, 0, 0u)) to 91,
        )
        for ((producer, expected) in producers) {
            val loop = producer + listOf(LocalTee(0), BrIf(0))
            val module = module(
                parameters = 1,
                pages = 1u,
                body = listOf(I32Const(7), Loop(BlockType.Empty, loop), get(0), Numeric(0x6a)),
            )
            val guest = instance(module)
            guest.memories.single().storeByte(12, 91)
            val store = guest.store
            val root = store.stack.acquireControl(
                ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
            )
            val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 1, 0, root)
            store.stack.frames.addLast(frame)
            store.stack.locals.addLastI32(12)
            val program = checkNotNull(store.code.i32.plan(frame, root))
            val pause = store.requestPause()
            val before = store.meter.remaining
            assertEquals(false, program.execute(store, frame))
            assertEquals(ControlKind.Loop, frame.controls.last().kind)
            assertEquals(loop.lastIndex, frame.controls.last().pc)
            assertEquals(1, frame.controls.last().stackBase)
            assertEquals(listOf(Value.I32(expected)), store.stack.locals.toList())
            assertEquals(listOf(Value.I32(7), Value.I32(expected)), store.stack.values.toList())
            assertEquals(before - (2 + loop.lastIndex), store.meter.remaining)
            val active = frame.controls.last()
            val site = sourcePosition(frame.functionIndex, active.body, active.pc)
            module.visitStackMaps(listOf(site)) { _, map ->
                assertEquals(store.stack.values.toList().map { it.valueType() }, map.operands)
                assertEquals(store.stack.locals.toList().map { it.valueType() }, map.locals)
                assertEquals(active.stackBase, map.branchTarget(0).stackBase)
                assertEquals(site.copy(pc = 0), map.branchTarget(0).continuation)
            }
            pause.resume()
        }
    }

    @Test
    fun teeBranchFallthroughAndCountdownMatchOrdinaryExecution(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            locals = 1,
            body = listOf(
                Loop(BlockType.Empty, listOf(
                    get(1), get(0), Numeric(0x6a), set(1),
                    get(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
                )),
                get(1), get(0), Numeric(0x6a),
            ),
        )
        for (interval in listOf(1, 9, 15, 17, 127, 16384)) {
            val ordinary = instance(module, observed.copy(checkpointInterval = interval))
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            for (input in listOf(1, 17, 400)) {
                assertEquals(ordinary.run(input), fast.run(input))
                assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
            }
        }
        val fast = instance(module, StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent))
        assertEquals(listOf(Value.I32(80200)), fast.run(400))
    }

    @Test
    fun isolatedLoopsRestoreOuterResultsAndPendingBranchArguments(): Unit = runBlocking {
        // The leading nop forces an isolated loop. The enclosing block needs
        // a result, and there is a second, unrelated operand below the block.
        for (condition in listOf(
            listOf(get(0)),
            listOf(get(0), Numeric(0x45)),
            listOf(get(0), I32Const(0), Numeric(0x47)),
            listOf(get(0), I32Const(1), Numeric(0x6a), LocalTee(1)),
        )) {
            val loop = listOf(I32Const(40)) + condition + listOf(BrIf(1), set(1), I32Const(0), BrIf(0))
            val module = module(
                parameters = 1, locals = 1,
                body = listOf(
                    Instr.Nop, I32Const(2),
                    Block(BlockType.Single(ValType.I32), listOf(Loop(BlockType.Empty, loop), I32Const(7))),
                    Numeric(0x6a), get(1), Numeric(0x6a),
                ),
            )
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                val ordinary = instance(module, observed)
                for (input in listOf(0, -1, 1, Int.MAX_VALUE)) {
                    assertEquals(ordinary.run(input), fast.run(input))
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                    }
                }
                assertTrue(fast.store.code.i32.usedWords > 0)
            }
        }
    }

    @Test
    fun onlyTheTakenExitLeavesAnIsolatedLoopWithAnOuterBackedge(): Unit = runBlocking {
        val module = module(
            parameters = 1, locals = 1,
            body = listOf(
                Instr.Nop,
                Loop(BlockType.Empty, listOf(
                    // An unsupported instruction keeps the outer loop in the dispatcher.
                    Instr.Nop,
                    Loop(BlockType.Empty, listOf(
                        get(1), I32Const(1), Numeric(0x6a), set(1),
                        get(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(1),
                    )),
                )),
                get(1),
            ),
        )
        for (interval in listOf(1, 11, 23, 16384)) {
            val ordinary = instance(module, observed.copy(checkpointInterval = interval))
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            assertEquals(ordinary.run(31), fast.run(31))
            assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
            assertTrue(fast.store.code.i32.usedWords > 0)
        }
    }

    @Test
    fun isolatedLoopsKeepUnconditionalAndTableExitsInTheDispatcher(): Unit = runBlocking {
        for (exit in listOf(listOf(Br(1)), listOf(get(0), BrTable(intArrayOf(1), 1)))) {
            val loop = listOf(get(0), I32Const(1), Numeric(0x6a), set(0)) + exit
            val module = module(
                parameters = 1,
                body = listOf(
                    Instr.Nop,
                    Block(BlockType.Empty, listOf(Loop(BlockType.Empty, loop), I32Const(0), set(0))),
                    get(0),
                ),
            )
            val guest = instance(module)
            assertEquals(listOf(Value.I32(42)), guest.run(41))
            assertEquals(0, guest.store.code.i32.usedWords)
        }
    }

    @Test
    fun isolatedLoopsCanReturnToTheDispatcherAtAnOuterBranch(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            body = listOf(
                Instr.Nop,
                Block(
                    BlockType.Empty,
                    listOf(
                        Loop(
                            BlockType.Empty,
                            listOf(get(0), I32Const(2), Numeric(0x48), BrIf(1), I32Const(0), set(0)),
                        ),
                    ),
                ),
                get(0),
            ),
        )
        val guest = instance(module)
        assertEquals(listOf(Value.I32(1)), guest.run(1))
        assertEquals(listOf(Value.I32(0)), guest.run(2))
        assertTrue(guest.store.code.i32.usedWords > 0)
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
            fun operand(): Instr = if (random.nextBoolean()) get(random.nextInt(1, 5)) else I32Const(random.nextInt())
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
                    else -> body += listOf(LocalTee(dest), get(dest), operation())
                }
                body += set(dest)
                val address = I32Const(random.nextInt(60))
                body += listOf(address, get(dest), Instr.Store(0x36, 0, 0u))
                body += listOf(address, Instr.Load(0x2e, 0, 1u), set(random.nextInt(1, 5)))
            }
            body += listOf(get(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0))
            val module = module(
                parameters = 3, locals = 2, pages = 1u,
                body = listOf(Loop(BlockType.Empty, body), get(1), get(2), Numeric(0x73)),
            )
            val args = intArrayOf(random.nextInt(1, 9), random.nextInt(), random.nextInt())
            val reference = instance(module, scalar)
            val expected = reference.run(*args)
            val bytes = reference.memories.single().load(0, 64)
            for (config in listOf(
                StoreConfig(), StoreConfig(checkpointInterval = random.nextInt(1, 170)),
                StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent),
            )) {
                val guest = instance(module, config)
                assertEquals(expected, guest.run(*args), "case $case, $config")
                assertContentEquals(bytes, guest.memories.single().load(0, 64), "case $case, $config")
                if (config.checkpointMode == CheckpointMode.Enabled) {
                    val traced = instance(module, observed.copy(checkpointInterval = config.checkpointInterval))
                    assertEquals(expected, traced.run(*args))
                    assertEquals(
                        traced.store.meter.remaining, guest.store.meter.remaining,
                        "countdown for case $case, $config",
                    )
                }
                assertTrue(guest.store.code.i32.usedWords > 0)
            }
        }
    }

    private fun recursive(trap: Boolean = false): Module = module(
        parameters = 2,
        pages = if (trap) 1u else null,
        body = listOf(
            get(0), I32Const(0), Numeric(0x4a),
            If(
                BlockType.Single(ValType.I32),
                listOf(
                    get(1), get(0), I32Const(1), Numeric(0x6b),
                    get(1), I32Const(1), Numeric(0x6a), Call(0), Numeric(0x6a),
                ),
                if (trap) listOf(get(1), Instr.Load(0x28, 0, 0u)) else listOf(get(1)),
            ),
        ),
    )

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
                            get(0), I32Const(1), Numeric(0x6a), set(0),
                            I32Const(0), Instr.Load(0x2d, 0, 0u), BrIf(1), Br(0),
                        ),
                    ),
                ),
            ),
            get(0),
        ),
    )

    private fun module(parameters: Int = 0, locals: Int = 0, pages: ULong? = null, body: List<Instr>): Module =
        ModuleBuilder().apply {
            types += FuncType(List(parameters) { ValType.I32 }, listOf(ValType.I32))
            if (pages != null) memories += Memory(MemoryType(Limits(pages, 2u)))
            functions += Function(0, List(locals) { ValType.I32 }, body)
            exports += Export("run", ExportDesc.Function(0))
        }.build(HEADER).also(ModuleValidator::validate)

    private fun instance(module: Module, config: StoreConfig = StoreConfig()): Instance =
        Instance(Store(config), module, ResolvedImports())

    private companion object {
        val HEADER = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)
    }

    private fun get(index: Int) = LocalGet(index)
    private fun set(index: Int) = LocalSet(index)
    private suspend fun Instance.run(vararg arguments: Int): List<Value> =
        invoke("run", arguments.map { Value.I32(it) })
}
