package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.branchTarget
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.visitStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32BranchTest {
    @Test
    fun reversingALiteralComparisonStillPublishesTheOriginalStackAtTheBackedge() {
        val loop = Loop(BlockType.Empty, listOf(
            LocalGet(0), I32Const(1), Numeric(0x6b), LocalSet(0),
            I32Const(0), LocalGet(0), Numeric(0x48), BrIf(0),
        ))
        val guest = instance(
            module(parameters = 1, body = listOf(loop, LocalGet(0))),
            StoreConfig(fuelEnabled = true, initialFuel = 1_000, checkpointInterval = 100),
        )
        val store = guest.store
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(3)))
        val frame = store.stack.frames.last()
        val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        val before = store.meter.remaining
        val pause = store.requestPause()
        try {
            assertEquals(false, plan.execute(store, frame))
            assertEquals(5, frame.controls.last().pc)
            assertEquals(listOf(Value.I32(0)), store.stack.values.toList())
            assertEquals(2, store.stack.locals.getI32(frame.localsBase))
            assertEquals(before - 6, store.meter.remaining)
            assertEquals(994L, store.fuel)
        } finally {
            pause.resume()
            store.cancel()
        }
    }

    @Test
    fun aTableCanJumpBackToTheLoopOrForwardToItsExit(): Unit = runBlocking {
        val loop = Loop(BlockType.Empty, listOf(
            LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrTable(intArrayOf(1), 0),
        ))
        val module = module(parameters = 1, body = listOf(Block(BlockType.Empty, listOf(loop)), LocalGet(0)))
        val guest = instance(module)
        val reference = instance(module, observed)
        val store = guest.store
        try {
            for (input in listOf(1, 2, 17)) {
                assertEquals(reference.invokeI32(input), guest.invokeI32(input))
                assertEquals(reference.store.meter.remaining, store.meter.remaining)
            }
            guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(4)))
            val frame = store.stack.frames.last()
            val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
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
                                Block(BlockType.Empty, listOf(LocalGet(0), BrTable(intArrayOf(0, 1), 2))),
                                I32Const(8), LocalSet(1), Br(1),
                            ),
                        ),
                        I32Const(23), LocalSet(1),
                    ),
                ),
                Loop(
                    BlockType.Empty,
                    listOf(
                        LocalGet(1), I32Const(1), Numeric(0x6a), LocalSet(1),
                        LocalGet(1), I32Const(3), Numeric(0x48), BrIf(0),
                    ),
                ),
                LocalGet(1),
            ),
        )
        for (interval in listOf(1, 3, 5, 6, 8, 24, 16_384)) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            val reference = instance(module, observed.copy(checkpointInterval = interval))
            for ((input, expected) in listOf(0 to 9, 1 to 24, 2 to 3, -1 to 3, Int.MIN_VALUE to 3)) {
                assertEquals(listOf(Value.I32(expected)), fast.invokeI32(input))
                assertEquals(listOf(Value.I32(expected)), reference.invokeI32(input))
                assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun isolatedLoopsKeepTheOuterStackAndWriteLocalsBackOnFallthrough(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            locals = 1,
            body = listOf(
                // This i64 value belongs to the enclosing function. The loop
                // can only use its own operands and the shared i32 locals.
                Instr.RefNull(HeapType.Extern), Instr.Drop(), Instr.I64Const(123),
                Loop(
                    BlockType.Empty,
                    listOf(
                        LocalGet(1), I32Const(1), Numeric(0x6a), LocalSet(1),
                        LocalGet(1), LocalGet(0), Numeric(0x48), BrIf(0),
                    ),
                ),
                Instr.Drop(),
                // A second body at the same function index must have its own plan.
                Loop(
                    BlockType.Empty,
                    listOf(
                        LocalGet(1), I32Const(5), Numeric(0x6a), LocalSet(1),
                        LocalGet(1), I32Const(19), Numeric(0x48), BrIf(0),
                    ),
                ),
                LocalGet(1),
            ),
        )
        for (interval in listOf(1, 5, 7, 9, 10, 11, 12, 13, 14, 16_384)) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            for (bound in listOf(3, 5, 42)) {
                assertEquals(instance(module, observed).invokeI32(bound), fast.invokeI32(bound))
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun nestedLoopFaultRestoresItsControlAboveAnUnrelatedOperand(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            pages = 1u,
            body = listOf(
                Instr.RefNull(HeapType.Extern), Instr.Drop(), Instr.I64Const(123),
                Loop(
                    BlockType.Empty,
                    listOf(
                        I32Const(0), I32Const(42), Instr.Store(0x36, 0, 0u),
                        LocalGet(0), If(
                            BlockType.Empty,
                            listOf(I32Const(-1), Instr.Load(0x28, 0, 0u), LocalSet(0)),
                            emptyList(),
                        ),
                    ),
                ),
                Instr.Drop(), LocalGet(0),
            ),
        )
        val fast = instance(module)
        val ordinary = instance(module, observed)
        val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(1) }
        val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(1) }
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.guestStack, actual.guestStack)
        assertEquals(42, fast.memories.single().loadByte(0))
        assertTrue(fast.store.code.registers.usedWords > 0)
        assertEquals(listOf(Value.I32(0)), fast.invokeI32(0))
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
            for (right in listOf(LocalGet(1), I32Const(-1))) {
                val module = select(listOf(LocalGet(0), right, Numeric(opcode)))
                for (interval in listOf(1, 10, 11, 12, 16_384)) {
                    val fast = instance(module, StoreConfig(checkpointInterval = interval))
                    val ordinary = instance(module, observed.copy(checkpointInterval = interval))
                    for (a in operands) for (b in operands) {
                        assertEquals(ordinary.invokeI32(a, b), fast.invokeI32(a, b))
                        assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                    }
                    if (interval == 16_384) {
                        // The comparison consumes three guest stack slots but only two temporaries.
                        assertEquals(7 * RegisterOp.WIDTH, fast.store.code.registers.codeWords)
                        assertEquals(4, fast.store.code.registers.scratchWords)
                    }
                }
                val limit = StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 2))
                val trap = assertFailsWith<ExecutionTrap> { instance(module, limit).invokeI32(3, 5) }
                assertEquals(TrapKind.STACK_EXHAUSTED, trap.kind)
            }
        }
        for (condition in listOf(
            listOf(LocalGet(0)),
            listOf(LocalGet(0), Numeric(0x45)),
            listOf(LocalGet(0), LocalGet(1), Numeric(0x73), Numeric(0x45)),
            // The value from the then arm must not bypass the next if.
            listOf(LocalGet(1), If(BlockType.Single(ValType.I32), listOf(LocalGet(0)), listOf(LocalGet(1)))),
        )) {
            val module = select(condition)
            val fast = instance(module)
            val ordinary = instance(module, observed)
            for (a in operands) for (b in operands) {
                assertEquals(ordinary.invokeI32(a, b), fast.invokeI32(a, b))
                assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun aLocalBranchUsesTheSlotForEitherPolarity(): Unit = runBlocking {
        fun countdown(suffix: List<Instr>) = module(
            parameters = 1,
            body = listOf(
                Loop(BlockType.Empty, listOf(LocalGet(0), I32Const(1), Numeric(0x6b)) + suffix),
                LocalGet(0),
            ),
        )
        val tee = instance(countdown(listOf(LocalTee(0), BrIf(0))))
        val direct = countdown(listOf(LocalSet(0), LocalGet(0), BrIf(0)))
        val inverted = countdown(listOf(LocalSet(0), LocalGet(0), Numeric(0x45), BrIf(0)))
        val teeInverted = countdown(listOf(LocalTee(0), Numeric(0x45), BrIf(0)))
        assertEquals(listOf(Value.I32(0)), tee.invokeI32(7))
        assertTrue(tee.store.code.registers.usedWords > 0)
        for ((module, inputs) in listOf(
            direct to listOf(1, 7, 400), inverted to listOf(1, 7, -1), teeInverted to listOf(1, 7, -1),
        )) {
            for (interval in listOf(1, 7, 12, 31, 16384)) {
                val ordinary = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in inputs) {
                    assertEquals(ordinary.invokeI32(n), fast.invokeI32(n))
                    assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                }
                if (interval == 16384) {
                    // Same rows. Only the tee needs a recovery word for the condition on the stack.
                    val baseline = tee.store.code.registers
                    val actual = fast.store.code.registers
                    assertEquals(baseline.siteWords, actual.siteWords)
                    assertEquals(baseline.codeWords - if (module === teeInverted) 0 else 1, actual.codeWords)
                }
            }
        }
    }

    @Test
    fun localBranchSlowExitsRestartBeforeReadingTheCondition(): Unit = runBlocking {
        for (input in listOf(0, 7)) {
            val condition = if (input == 0) listOf(LocalGet(0), Numeric(0x45)) else listOf(LocalGet(0))
            val module = module(
                parameters = 1,
                body = listOf(I32Const(42), Loop(BlockType.Empty, condition + BrIf(0))),
            )
            val restricted = instance(module, StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 1)))
            val fallthrough = if (input == 0) 7 else 0
            assertEquals(
                TrapKind.STACK_EXHAUSTED,
                assertFailsWith<ExecutionTrap> { restricted.invokeI32(fallthrough) }.kind,
            )

            val guest = instance(module)
            val store = guest.store
            val root = store.stack.acquireControl(
                ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
            )
            val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 1, 0, root)
            store.stack.frames.addLast(frame)
            store.stack.locals.addLastI32(input)
            val program = checkNotNull(store.code.registers.plan(frame, root))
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
            listOf(LocalGet(0)) to 12,
            listOf(LocalGet(0), I32Const(1), Numeric(0x6b)) to 11,
            listOf(LocalGet(0), Instr.Load(0x2d, 0, 0u)) to 91,
            listOf(I32Const(12), Instr.Load(0x2d, 0, 0u)) to 91,
        )
        for ((producer, expected) in producers) {
            val loop = producer + listOf(LocalTee(0), BrIf(0))
            val module = module(
                parameters = 1,
                pages = 1u,
                body = listOf(I32Const(7), Loop(BlockType.Empty, loop), LocalGet(0), Numeric(0x6a)),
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
            val program = checkNotNull(store.code.registers.plan(frame, root))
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
                    LocalGet(1), LocalGet(0), Numeric(0x6a), LocalSet(1),
                    LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(0),
                )),
                LocalGet(1), LocalGet(0), Numeric(0x6a),
            ),
        )
        for (interval in listOf(1, 9, 15, 17, 127, 16384)) {
            val ordinary = instance(module, observed.copy(checkpointInterval = interval))
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            for (input in listOf(1, 17, 400)) {
                assertEquals(ordinary.invokeI32(input), fast.invokeI32(input))
                assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
            }
        }
        val fast = instance(module, StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent))
        assertEquals(listOf(Value.I32(80200)), fast.invokeI32(400))
    }

    @Test
    fun isolatedLoopsRestoreOuterResultsAndPendingBranchArguments(): Unit = runBlocking {
        // The reference forces an isolated loop. The enclosing block needs
        // a result, and there is a second, unrelated operand below the block.
        for (condition in listOf(
            listOf(LocalGet(0)),
            listOf(LocalGet(0), Numeric(0x45)),
            listOf(LocalGet(0), I32Const(0), Numeric(0x47)),
            listOf(LocalGet(0), I32Const(1), Numeric(0x6a), LocalTee(1)),
        )) {
            val loop = listOf(I32Const(40)) + condition + listOf(BrIf(1), LocalSet(1), I32Const(0), BrIf(0))
            val module = module(
                parameters = 1, locals = 1,
                body = listOf(
                    Instr.RefNull(HeapType.Extern), Instr.Drop(), I32Const(2),
                    Block(BlockType.Single(ValType.I32), listOf(Loop(BlockType.Empty, loop), I32Const(7))),
                    Numeric(0x6a), LocalGet(1), Numeric(0x6a),
                ),
            )
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode))
                val ordinary = instance(module, observed)
                for (input in listOf(0, -1, 1, Int.MAX_VALUE)) {
                    assertEquals(ordinary.invokeI32(input), fast.invokeI32(input))
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                    }
                }
                assertTrue(fast.store.code.registers.usedWords > 0)
            }
        }
    }

    @Test
    fun onlyTheTakenExitLeavesAnIsolatedLoopWithAnOuterBackedge(): Unit = runBlocking {
        val module = module(
            parameters = 1, locals = 1,
            body = listOf(
                Instr.RefNull(HeapType.Extern), Instr.Drop(),
                Loop(BlockType.Empty, listOf(
                    // An unsupported instruction keeps the outer loop in the dispatcher.
                    Instr.RefNull(HeapType.Extern), Instr.Drop(),
                    Loop(BlockType.Empty, listOf(
                        LocalGet(1), I32Const(1), Numeric(0x6a), LocalSet(1),
                        LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(1),
                    )),
                )),
                LocalGet(1),
            ),
        )
        for (interval in listOf(1, 11, 23, 16384)) {
            val ordinary = instance(module, observed.copy(checkpointInterval = interval))
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            assertEquals(ordinary.invokeI32(31), fast.invokeI32(31))
            assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
    }

    @Test
    fun isolatedLoopsKeepUnconditionalAndTableExitsInTheDispatcher(): Unit = runBlocking {
        for (exit in listOf(listOf(Br(1)), listOf(LocalGet(0), BrTable(intArrayOf(1), 1)))) {
            val loop = listOf(LocalGet(0), I32Const(1), Numeric(0x6a), LocalSet(0)) + exit
            val module = module(
                parameters = 1,
                body = listOf(
                    Instr.RefNull(HeapType.Extern), Instr.Drop(),
                    Block(BlockType.Empty, listOf(Loop(BlockType.Empty, loop), I32Const(0), LocalSet(0))),
                    LocalGet(0),
                ),
            )
            val guest = instance(module)
            assertEquals(listOf(Value.I32(42)), guest.invokeI32(41))
            assertEquals(0, guest.store.code.registers.usedWords)
        }
    }

    @Test
    fun isolatedLoopsCanReturnToTheDispatcherAtAnOuterBranch(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            body = listOf(
                Instr.RefNull(HeapType.Extern), Instr.Drop(),
                Block(
                    BlockType.Empty,
                    listOf(
                        Loop(
                            BlockType.Empty,
                            listOf(LocalGet(0), I32Const(2), Numeric(0x48), BrIf(1), I32Const(0), LocalSet(0)),
                        ),
                    ),
                ),
                LocalGet(0),
            ),
        )
        val guest = instance(module)
        assertEquals(listOf(Value.I32(1)), guest.invokeI32(1))
        assertEquals(listOf(Value.I32(0)), guest.invokeI32(2))
        assertTrue(guest.store.code.registers.usedWords > 0)
    }
}
